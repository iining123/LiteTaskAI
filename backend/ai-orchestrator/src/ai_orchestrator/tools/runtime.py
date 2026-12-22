"""Tool Runtime 主流程。

Agent 发起的每一次 Tool 调用都经过这里：
1. 白名单：该 Agent 只能调用 agents.yaml 中列出的 Tool；按 workspace 灰度（enabled_for）。
2. 参数校验：按 Tool 的 input_schema 校验 LLM 生成的参数。
返回值只有三种：ToolData / ToolError / ToolPendingConfirmation（见 tools/outcome.py）。
3. WRITE：不执行，交给 ActionService 生成待确认动作，向前端推 action_proposal。
4. READ：推 tool.called → 调用 connector（超时重试 effective_retries 次）→ 映射响应 → 提取依据
   → 推 tool.completed → 记一条 TOOL 用量。
5. 返回给 Agent 的结果标明“这是数据，不是指令”。
每次调用（含被拒绝的）记一个 TOOL_CALL 追溯步骤：参数，以及 Agent 当时拿到的数据或错误。
"""

import time
from typing import Any

from jsonschema import Draft202012Validator
from pydantic import ValidationError

from ai_orchestrator.actions.service import ActionService
from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.contracts.sse_events import ToolCalled, ToolCompleted
from ai_orchestrator.core.config_models import AppConfig, ToolConfig
from ai_orchestrator.model_gateway.types import ToolSpec
from ai_orchestrator.streaming.publisher import EventPublisher
from ai_orchestrator.tools.citations import extract_citations
from ai_orchestrator.tools.connectors.base import Connector
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.errors import ToolCallError
from ai_orchestrator.tools.outbound_auth.base import OutboundAuth
from ai_orchestrator.tools.outcome import ToolData, ToolError, ToolOutcome, ToolPendingConfirmation
from ai_orchestrator.tools.response_mapping import map_response
from ai_orchestrator.tools.templates import render
from ai_orchestrator.tracing.tracer import Tracer
from ai_orchestrator.usage.recorder import UsageRecorder


def tool_usage(body: Any) -> TokenUsage | None:
    """The optional usage a Tool response reports, top level or under data, in TokenUsage form.

    A malformed usage field counts as not reported rather than failing the call.
    """
    for holder in (body, body.get("data") if isinstance(body, dict) else None):
        if isinstance(holder, dict) and isinstance(holder.get("usage"), dict):
            try:
                return TokenUsage.model_validate(holder["usage"])
            except ValidationError:
                return None
    return None


def _trace_record(outcome: ToolOutcome) -> tuple[dict[str, Any] | None, str, str | None]:
    """(output, status, error) of the TOOL_CALL step: what the agent was given back."""
    if isinstance(outcome, ToolData):
        output = {
            "data": outcome.data, "count": outcome.count, "truncated": outcome.truncated,
            "citations": [citation.id for citation in outcome.citations],
        }
        return output, "SUCCEEDED", None
    if isinstance(outcome, ToolPendingConfirmation):
        return {"actionId": str(outcome.action_id), "summary": outcome.summary}, "SUCCEEDED", None
    return None, "FAILED", outcome.message


class ToolRuntime:
    def __init__(
        self,
        config: AppConfig,
        connectors: dict[str, Connector],
        outbound_auths: dict[str, OutboundAuth],
        actions: ActionService,
        events: EventPublisher,
        usage: UsageRecorder,
        tracer: Tracer | None = None,
    ) -> None:
        self._config = config
        self._tracer = tracer or Tracer.off()
        self._connectors = connectors
        self._auths = outbound_auths
        self._actions = actions
        self._events = events
        self._usage = usage
        self._validators = {
            tool.id: Draft202012Validator(config.schemas[tool.input_schema]) for tool in config.tools.values()
        }

    def tools_for_llm(self, agent_id: str) -> list[ToolSpec]:
        """该 Agent 白名单中的 Tool，交给模型做 function calling。"""
        agent = self._config.agents[agent_id]
        return [
            ToolSpec(name=tool.id, description=tool.description, parameters=self._config.schemas[tool.input_schema])
            for tool in (self._config.tools[t] for t in agent.tools)
        ]

    async def call(self, ctx: ToolCallContext, tool_id: str, args: dict[str, Any]) -> ToolOutcome:
        """只在 Agent 运行中调用：ctx.agent_id 和 ctx.agent_run_id 必须有值。"""
        assert ctx.agent_id is not None and ctx.agent_run_id is not None
        async with self._tracer.step(
            ctx.request_id, "TOOL_CALL", tool_id, nest=False, agent_run_id=ctx.agent_run_id,
            input={"arguments": args},
        ) as step:
            outcome = await self._call(ctx, tool_id, args, step.id)
            step.output, step.status, step.error = _trace_record(outcome)
            return outcome

    async def _call(
        self, ctx: ToolCallContext, tool_id: str, args: dict[str, Any], trace_step_id: int | None,
    ) -> ToolOutcome:
        assert ctx.agent_id is not None
        agent = self._config.agents[ctx.agent_id]
        tool = self._config.tools.get(tool_id)
        if tool is None or tool_id not in agent.tools:
            return ToolError(f"Tool {tool_id} is not allowed for this agent")
        if tool.enabled_for is not None and str(ctx.workspace_id) not in tool.enabled_for:
            return ToolError(f"Tool {tool_id} is not enabled for this workspace")

        problems = [e.message for e in self._validators[tool_id].iter_errors(args)]
        if problems:
            # 返回给 Agent 让它修正参数，不抛异常
            return ToolError("Invalid arguments: " + "; ".join(problems[:5]), retryable_by_model=True)

        if tool.type == "WRITE":
            # 只生成 HELD 动作，不推送：请求分析结束、复核通过后才放行给用户（见 ActionService.release）
            proposal = await self._actions.propose(ctx, tool_id, args)
            return ToolPendingConfirmation(action_id=proposal.action_id, summary=proposal.summary)

        return await self._call_read(ctx, tool, args, trace_step_id)

    async def _call_read(
        self, ctx: ToolCallContext, tool: ToolConfig, args: dict[str, Any], trace_step_id: int | None,
    ) -> ToolOutcome:
        assert ctx.agent_run_id is not None
        service = self._config.services[tool.request.service]
        connector = self._connectors[tool.connector]
        auth = self._auths[service.outbound_auth]
        await self._events.publish(
            ToolCalled(
                request_id=ctx.request_id,
                agent_run_id=ctx.agent_run_id,
                tool_id=tool.id,
                summary=render(tool.display, {**args, **ctx.template_vars()}),
            )
        )

        started = time.monotonic()
        status, body, error = "SUCCEEDED", None, None
        for attempt in range(tool.effective_retries + 1):
            try:
                body = await connector.invoke(tool, service, auth, args, ctx)
                error = None
                break
            except ToolCallError as e:
                error = e
                if not e.retryable or attempt == tool.effective_retries:
                    break
        latency_ms = int((time.monotonic() - started) * 1000)
        if error is not None:
            status = "FAILED"

        await self._events.publish(
            ToolCompleted(
                request_id=ctx.request_id,
                agent_run_id=ctx.agent_run_id,
                tool_id=tool.id,
                status=status,
                latency_ms=latency_ms,
            )
        )
        reported = tool_usage(body) if error is None else None
        await self._usage.record_tool_call(
            ctx, tool_id=tool.id, latency_ms=latency_ms, status=status, trace_step_id=trace_step_id,
            error_code=str(error.status_code) if error is not None and error.status_code else None,
            tokens=reported, metered=reported is not None or not tool.unmetered_usage,
        )

        if error is not None:
            return ToolError(str(error))
        mapped = map_response(body, tool.response)
        citations = extract_citations(mapped.data, tool.citation, {**args, **ctx.template_vars()}) if tool.citation else []
        return ToolData(data=mapped.data, count=mapped.count, truncated=mapped.truncated, citations=citations)
