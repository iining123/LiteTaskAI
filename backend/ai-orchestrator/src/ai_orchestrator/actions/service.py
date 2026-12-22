"""待确认动作的生命周期：HELD → PROPOSED → EXECUTING → EXECUTED | FAILED，旁路 WITHDRAWN / REJECTED / EXPIRED。

HELD：Agent 提出后先扣着，用户看不到也不能确认；请求分析结束、planner 复核通过后由 Orchestrator 放行
（release）才变成 PROPOSED 并推给前端，过期时间从放行时算起。复核撤回、预算用完来不及复核、请求失败或
取消时改为 WITHDRAWN。这样分析进行中，本请求自己的写操作不会改动正在被分析的数据。

规则（文档 5）：
- 参数以服务端保存的为准；confirm 只接收 actionId 和可选的 editedArgs。
- editedArgs 只能包含 Tool 配置中 editable_fields 列出的字段，合并后按 schema 整体重新校验。
- 只有确认人能确认；过期作废；actionId 是幂等键，重复确认不会重复执行。
- 以确认人身份调用业务 API；业务 API 拒绝时记为 FAILED，并把错误转成人能看懂的提示。
- 执行结果作为 ACTION_RESULT 消息写入会话。
- 用户确认执行、拒绝各记一个追溯步骤（ACTION_CONFIRM / ACTION_REJECT），挂在原请求下；用户拒绝也是对 AI 建议的判定。
"""

import hashlib
import json
import logging
import time
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

from jsonschema import Draft202012Validator

from ai_orchestrator.actions.approver_policies.base import ApproverPolicy, ProposalRef
from ai_orchestrator.contracts.api import ActionView
from ai_orchestrator.contracts.sse_events import ActionProposal
from ai_orchestrator.core.config_models import AppConfig, ToolConfig, parse_duration_seconds
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.persistence.models import ActionProposalRow
from ai_orchestrator.persistence.repositories.actions import ActionsRepository
from ai_orchestrator.persistence.repositories.conversations import ConversationsRepository
from ai_orchestrator.persistence.repositories.requests import RequestsRepository
from ai_orchestrator.streaming.publisher import EventPublisher
from ai_orchestrator.tools.connectors.base import Connector
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.errors import ToolCallError
from ai_orchestrator.tools.outbound_auth.base import OutboundAuth
from ai_orchestrator.tools.templates import render
from ai_orchestrator.tracing.tracer import Tracer

log = logging.getLogger(__name__)


def args_hash(args: dict[str, Any]) -> str:
    """参数按键排序后序列化为 JSON，取 sha256。"""
    canonical = json.dumps(args, sort_keys=True, ensure_ascii=False, separators=(",", ":"), default=str)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _estimate_tokens(text: str) -> int:
    # ACTION_RESULT 只是一句简短结果，粗略估算即可（中文约 1 字 1 token）
    return max(1, len(text))


class ActionService:
    def __init__(
        self,
        config: AppConfig,
        approver_policies: dict[str, ApproverPolicy],
        connectors: dict[str, Connector],
        outbound_auths: dict[str, OutboundAuth],
        repository: ActionsRepository,
        conversations: ConversationsRepository,
        requests: RequestsRepository,  # 由 request_id 查 conversation_id，写 ACTION_RESULT 消息用
        events: EventPublisher,
        usage,  # UsageRecorder；确认后的执行也记一条 TOOL 用量
        tracer: Tracer | None = None,
    ) -> None:
        self._config = config
        self._tracer = tracer or Tracer.off()
        self._policies = approver_policies
        self._connectors = connectors
        self._auths = outbound_auths
        self._repo = repository
        self._conversations = conversations
        self._requests = requests
        self._events = events
        self._usage = usage
        self._validators = {
            tool.id: Draft202012Validator(config.schemas[tool.input_schema])
            for tool in config.tools.values()
            if tool.type == "WRITE"
        }

    async def propose(self, ctx: ToolCallContext, tool_id: str, args: dict[str, Any]) -> ActionProposal:
        """由 Tool Runtime 在拦下 WRITE 工具时调用：按 confirm_by 选确认人，以 HELD 写入 action_proposals。
        返回的 action_proposal 事件此时不推送，放行时才推送。summary 用 Tool 的 confirm 文案渲染。"""
        tool = self._write_tool(tool_id)
        confirm_by = tool.effective_confirm_by
        assignment = self._policies[confirm_by].assign(ctx.user, ctx.project_id)
        summary = self._summary(tool, args)
        expires_at = self._expires_at(tool, datetime.now(UTC))  # 放行时重新计算

        row = await self._repo.create(
            request_id=ctx.request_id,
            user_id=ctx.user.user_id,
            workspace_id=ctx.workspace_id,
            project_id=ctx.project_id,
            tool_id=tool_id,
            args=args,
            args_hash=args_hash(args),
            summary=summary,
            confirm_by=confirm_by,
            approver_user_id=assignment.approver_user_id,
            required_role=assignment.required_role,
            expires_at=expires_at,
        )
        return ActionProposal(
            request_id=ctx.request_id,
            action_id=row.id,
            tool_id=tool_id,
            summary=summary,
            args=args,
            editable_fields=list(tool.editable_fields),
            expires_at=expires_at,
        )

    async def release(self, action_ids: list[UUID]) -> list[ActionProposal]:
        """把复核通过的 HELD 动作放行为 PROPOSED 并推送给前端；过期时间从现在算起。

        期间已被撤回的动作（例如请求被取消）不会放行。返回实际放行的动作事件。
        """
        rows = [row for action_id in action_ids if (row := await self._repo.get(action_id)) is not None]
        now = datetime.now(UTC)
        expires_at = {row.id: self._expires_at(self._write_tool(row.tool_id), now) for row in rows}
        released = await self._repo.release([row.id for row in rows], expires_at)
        events = [
            ActionProposal(
                request_id=row.request_id,
                action_id=row.id,
                tool_id=row.tool_id,
                summary=row.summary,
                args=row.args,
                editable_fields=list(self._write_tool(row.tool_id).editable_fields),
                expires_at=row.expires_at,
            )
            for row in released
        ]
        for event in events:
            await self._events.publish(event)
        return events

    async def withdraw(self, action_ids: list[UUID], reason: str) -> int:
        """撤回仍在 HELD 的动作（复核撤回，或来不及复核）。"""
        return await self._repo.withdraw(action_ids, reason=reason, now=datetime.now(UTC))

    async def withdraw_open(self, request_id: UUID, reason: str) -> int:
        """请求失败或取消时，撤回它所有还没开始执行的动作（HELD 或 PROPOSED）。"""
        return await self._repo.withdraw_open(request_id, reason=reason, now=datetime.now(UTC))

    async def confirm(self, action_id: UUID, caller: UserContext, edited_args: dict[str, Any] | None) -> ActionView:
        """顺序：取出动作 → approver_policy.can_confirm → 合并 edited_args 并按 schema 校验
        → repository.claim_for_execution（抢不到说明已处理或已过期）→ 以确认人身份调用 connector
        → mark_executed / mark_failed → 写一条 ACTION_RESULT 消息。

        错误：不存在 40401；无权确认 40301；已处理 40905；已过期 41001。
        """
        row = await self._get_for_caller(action_id, caller)
        now = datetime.now(UTC)
        self._ensure_pending(row, now)

        tool = self._write_tool(row.tool_id)
        args = self._merge_edited_args(tool, row.args, edited_args)
        if not await self._repo.claim_for_execution(
            action_id, approved_by=caller.user_id, args=args, args_hash=args_hash(args), now=now
        ):
            # 检查之后被并发确认、拒绝或恰好过期；以数据库当前状态为准
            latest = await self._repo.get(action_id)
            self._ensure_pending(latest or row, datetime.now(UTC))
            raise AiError(ErrorCode.ACTION_ALREADY_HANDLED, "This action has already been handled")

        summary = self._summary(tool, args)
        ctx = ToolCallContext(
            request_id=row.request_id,
            user=caller,
            workspace_id=row.workspace_id,
            project_id=row.project_id,
            agent_id=None,
            agent_run_id=None,
        )
        async with self._tracer.step(
            row.request_id, "ACTION_CONFIRM", tool.id, nest=False,
            input={
                "actionId": str(action_id), "arguments": args,
                "edited": bool(edited_args), "confirmedBy": str(caller.user_id),
            },
        ) as trace:
            view = await self._execute(action_id, tool, args, summary, ctx, trace.id)
            trace.output = {"status": view.status, "result": view.result}
            if view.status == "FAILED":
                trace.status, trace.error = "FAILED", view.error_message
            return view

    async def _execute(
        self, action_id: UUID, tool: ToolConfig, args: dict[str, Any], summary: str, ctx: ToolCallContext,
        trace_step_id: int | None,
    ) -> ActionView:
        """以确认人身份调用业务 API，并把结果落库。"""
        service = self._config.services[tool.request.service]
        connector = self._connectors[tool.connector]
        auth = self._auths[service.outbound_auth]

        started = time.monotonic()
        try:
            body = await connector.invoke(tool, service, auth, args, ctx)
        except ToolCallError as e:
            latency_ms = int((time.monotonic() - started) * 1000)
            error_code = str(e.status_code) if e.status_code else None
            error_message = f"Execution failed: {e}"
            await self._repo.mark_failed(action_id, error_code=error_code, error_message=error_message, now=datetime.now(UTC))
            await self._record_outcome(ctx, tool.id, latency_ms, "FAILED", error_code, trace_step_id,
                                       conversation_text=f"{summary}: {error_message}")
            return ActionView(action_id=action_id, tool_id=tool.id, summary=summary, status="FAILED",
                              error_message=error_message)
        except Exception:
            # 非预期错误也不能让动作停在 EXECUTING
            await self._repo.mark_failed(action_id, error_code=None, error_message="An internal error occurred during execution",
                                         now=datetime.now(UTC))
            raise

        latency_ms = int((time.monotonic() - started) * 1000)
        result = _result_payload(body)
        await self._repo.mark_executed(action_id, result=result, now=datetime.now(UTC))
        await self._record_outcome(ctx, tool.id, latency_ms, "SUCCEEDED", None, trace_step_id,
                                   conversation_text=f"Executed: {summary}")
        return ActionView(action_id=action_id, tool_id=tool.id, summary=summary, status="EXECUTED", result=result)

    async def reject(self, action_id: UUID, caller: UserContext) -> ActionView:
        row = await self._get_for_caller(action_id, caller)
        if not await self._repo.mark_rejected(action_id, now=datetime.now(UTC)):
            raise AiError(ErrorCode.ACTION_ALREADY_HANDLED, "This action has already been handled")
        rejected = await self._tracer.begin(
            row.request_id, "ACTION_REJECT", row.tool_id, nest=False,
            input={"actionId": str(action_id), "rejectedBy": str(caller.user_id)},
        )
        await self._tracer.end(rejected)
        try:
            request = await self._requests.get(row.request_id)
            if request is not None:
                text = f"Rejected: {row.summary}"
                await self._conversations.add_message(
                    conversation_id=request.conversation_id, workspace_id=row.workspace_id,
                    role="ACTION_RESULT", content=text, tokens=_estimate_tokens(text), request_id=row.request_id,
                )
        except Exception:
            log.exception("Could not save rejected action message action=%s", action_id)
        return ActionView(action_id=action_id, tool_id=row.tool_id, summary=row.summary, status="REJECTED")

    # ---------- 内部 ----------

    def _write_tool(self, tool_id: str) -> ToolConfig:
        tool = self._config.tools.get(tool_id)
        if tool is None or tool.type != "WRITE":
            raise AiError(ErrorCode.INTERNAL, f"Unknown write tool {tool_id}")
        return tool

    def _expires_at(self, tool: ToolConfig, now: datetime) -> datetime:
        expires_in = tool.expires_in or self._config.runtime.action_default_expires_in
        return now + timedelta(seconds=parse_duration_seconds(expires_in))

    def _summary(self, tool: ToolConfig, args: dict[str, Any]) -> str:
        assert tool.confirm is not None  # WRITE 工具启动时已校验必须有 confirm 文案
        return render(tool.confirm, args)

    async def _get_for_caller(self, action_id: UUID, caller: UserContext) -> ActionProposalRow:
        row = await self._repo.get(action_id)
        if row is None:
            raise AiError(ErrorCode.NOT_FOUND, "Pending action not found")
        policy = self._policies.get(row.confirm_by)
        ref = ProposalRef(
            action_id=row.id,
            initiator_user_id=row.user_id,
            project_id=row.project_id,
            approver_user_id=row.approver_user_id,
            required_role=row.required_role,
        )
        if policy is None or not await policy.can_confirm(ref, caller):
            raise AiError(ErrorCode.PROJECT_FORBIDDEN, "You are not allowed to handle this action")
        return row

    @staticmethod
    def _ensure_pending(row: ActionProposalRow, now: datetime) -> None:
        if row.status == "HELD":
            # 还在复核中，用户本不应看到它
            raise AiError(ErrorCode.NOT_FOUND, "Pending action not found")
        if row.status == "EXPIRED" or (row.status == "PROPOSED" and row.expires_at <= now):
            raise AiError(ErrorCode.ACTION_EXPIRED, "This action has expired; please submit the request again")
        if row.status != "PROPOSED":
            raise AiError(ErrorCode.ACTION_ALREADY_HANDLED, "This action has already been handled")

    def _merge_edited_args(
        self, tool: ToolConfig, saved: dict[str, Any], edited: dict[str, Any] | None
    ) -> dict[str, Any]:
        if not edited:
            return dict(saved)
        not_editable = sorted(set(edited) - set(tool.editable_fields))
        if not_editable:
            raise AiError(ErrorCode.INVALID_ARGUMENT, "These fields cannot be edited: " + ", ".join(not_editable))
        merged = {**saved, **edited}
        problems = [e.message for e in self._validators[tool.id].iter_errors(merged)]
        if problems:
            raise AiError(ErrorCode.INVALID_ARGUMENT, "Invalid arguments: " + "; ".join(problems[:5]))
        return merged

    async def _record_outcome(
        self, ctx: ToolCallContext, tool_id: str, latency_ms: int, status: str, error_code: str | None,
        trace_step_id: int | None, *, conversation_text: str,
    ) -> None:
        """动作状态已落库，此后的用量和消息写入失败只记日志，不改变返回给用户的执行结果。"""
        try:
            await self._usage.record_tool_call(
                ctx, tool_id=tool_id, latency_ms=latency_ms, status=status, error_code=error_code,
                trace_step_id=trace_step_id,
            )
        except Exception:
            log.exception("记录确认执行用量失败 request=%s tool=%s", ctx.request_id, tool_id)
        try:
            request = await self._requests.get(ctx.request_id)
            if request is None:
                log.warning("写 ACTION_RESULT 时找不到请求 %s", ctx.request_id)
                return
            await self._conversations.add_message(
                conversation_id=request.conversation_id,
                workspace_id=ctx.workspace_id,
                role="ACTION_RESULT",
                content=conversation_text,
                tokens=_estimate_tokens(conversation_text),
                request_id=ctx.request_id,
            )
        except Exception:
            log.exception("写 ACTION_RESULT 消息失败 request=%s", ctx.request_id)

    async def run_expiry_loop(self) -> None:
        """后台定时调用 expire_overdue()。"""
        raise NotImplementedError

    async def expire_overdue(self) -> int:
        """后台定时任务：把过期的 PROPOSED 标为 EXPIRED，返回处理条数。"""
        raise NotImplementedError


def _result_payload(body: Any) -> dict[str, Any]:
    """业务 API 返回 ApiResponse {code, message, data}，结果取 data；ActionView.result 必须是对象。"""
    data = body.get("data") if isinstance(body, dict) and "data" in body else body
    return data if isinstance(data, dict) else {"data": data}
