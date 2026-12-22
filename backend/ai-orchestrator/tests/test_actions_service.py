"""P4 写操作确认：propose（HELD）/ release / withdraw / confirm / reject。

仓储、connector、用量和会话都用假实现，行为按 P3 仓储方法注释（条件更新抢占、只能拒绝 PROPOSED）。
"""

import asyncio
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import AsyncMock
from uuid import UUID, uuid4

import pytest

from ai_orchestrator.actions.approver_policies.base import approver_policies
from ai_orchestrator.actions.service import ActionService, args_hash
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.persistence.models import ActionProposalRow
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.errors import ToolCallError
from ai_orchestrator.tools.outcome import ToolPendingConfirmation
from ai_orchestrator.tools.runtime import ToolRuntime

CONFIG_DIR = Path(__file__).resolve().parents[1] / "config"


class FakeActionsRepository:
    def __init__(self) -> None:
        self.rows: dict[UUID, ActionProposalRow] = {}

    async def create(self, **fields: Any) -> ActionProposalRow:
        row = ActionProposalRow(id=uuid4(), status="HELD", **fields)
        self.rows[row.id] = row
        return row

    async def release(self, action_ids: list[UUID], expires_at: dict[UUID, datetime]) -> list[ActionProposalRow]:
        released = []
        for action_id in action_ids:
            row = self.rows[action_id]
            if row.status == "HELD":
                row.status, row.expires_at = "PROPOSED", expires_at[action_id]
                released.append(row)
        return released

    async def withdraw(self, action_ids: list[UUID], *, reason: str, now: datetime) -> int:
        return self._withdraw([self.rows[i] for i in action_ids], ("HELD",), reason, now)

    async def withdraw_open(self, request_id: UUID, *, reason: str, now: datetime) -> int:
        rows = [row for row in self.rows.values() if row.request_id == request_id]
        return self._withdraw(rows, ("HELD", "PROPOSED"), reason, now)

    @staticmethod
    def _withdraw(rows: list[ActionProposalRow], statuses: tuple[str, ...], reason: str, now: datetime) -> int:
        hits = [row for row in rows if row.status in statuses]
        for row in hits:
            row.status, row.error_message, row.executed_at = "WITHDRAWN", reason, now
        return len(hits)

    async def get(self, action_id: UUID) -> ActionProposalRow | None:
        return self.rows.get(action_id)

    async def claim_for_execution(
        self, action_id: UUID, *, approved_by: UUID, args: dict[str, Any], args_hash: str, now: datetime
    ) -> bool:
        row = self.rows.get(action_id)
        if row is None or row.status != "PROPOSED" or row.expires_at <= now:
            return False
        row.status, row.approved_by, row.args, row.args_hash = "EXECUTING", approved_by, args, args_hash
        return True

    async def mark_executed(self, action_id: UUID, *, result: dict[str, Any], now: datetime) -> None:
        row = self.rows[action_id]
        row.status, row.result, row.executed_at = "EXECUTED", result, now

    async def mark_failed(self, action_id: UUID, *, error_code: str | None, error_message: str, now: datetime) -> None:
        row = self.rows[action_id]
        row.status, row.error_code, row.error_message, row.executed_at = "FAILED", error_code, error_message, now

    async def mark_rejected(self, action_id: UUID, *, now: datetime) -> bool:
        row = self.rows.get(action_id)
        if row is None or row.status != "PROPOSED":
            return False
        row.status, row.executed_at = "REJECTED", now
        return True


class FakeConnector:
    def __init__(self, error: ToolCallError | None = None) -> None:
        self.calls: list[tuple[dict[str, Any], ToolCallContext]] = []
        self.error = error

    async def invoke(self, tool, service, auth, args, ctx):
        self.calls.append((args, ctx))
        await asyncio.sleep(0)  # 让并发确认有机会交错
        if self.error is not None:
            raise self.error
        return {"code": 0, "message": "OK", "data": {"id": str(uuid4()), "issueKey": "DEMO-1", "title": args.get("title")}}


@pytest.fixture(scope="module")
def config():
    load_plugins()
    return load_config(CONFIG_DIR)


@pytest.fixture
def env(config):
    initiator = UserContext(user_id=uuid4(), username="alice", trace_id="t-1")
    conversation_id = uuid4()
    repo = FakeActionsRepository()
    connector = FakeConnector()
    usage = SimpleNamespace(record_tool_call=AsyncMock())
    conversations = SimpleNamespace(add_message=AsyncMock())
    requests = SimpleNamespace(get=AsyncMock(return_value=SimpleNamespace(conversation_id=conversation_id)))
    events = SimpleNamespace(publish=AsyncMock())
    service = ActionService(
        config,
        {"SELF": approver_policies.get("SELF")()},
        {"http": connector},
        {"forward_user_headers": SimpleNamespace(headers=lambda ctx: {})},
        repo,
        conversations,
        requests,
        events,
        usage,
    )
    ctx = ToolCallContext(
        request_id=uuid4(), user=initiator, workspace_id=uuid4(), project_id=uuid4(),
        agent_id="planning", agent_run_id=uuid4(),
    )
    return SimpleNamespace(
        service=service, repo=repo, connector=connector, usage=usage, conversations=conversations,
        initiator=initiator, ctx=ctx, conversation_id=conversation_id, events=events,
    )


async def hold_task(env, **args: Any):
    return await env.service.propose(env.ctx, "create_task", {"title": "补充登录接口测试", **args})


async def propose_task(env, **args: Any):
    """A proposal as the user sees it: held, then released after review."""
    event = await hold_task(env, **args)
    [released] = await env.service.release([event.action_id])
    return released


async def assert_error(code: ErrorCode, awaitable) -> AiError:
    with pytest.raises(AiError) as info:
        await awaitable
    assert info.value.code == code
    return info.value


# ---------- propose ----------


async def test_propose_assigns_initiator_and_renders_summary(env):
    before = datetime.now(UTC)
    event = await propose_task(env, priority="HIGH")

    row = env.repo.rows[event.action_id]
    assert row.status == "PROPOSED" and row.confirm_by == "SELF"
    assert env.events.publish.await_args.args[0] == event
    assert row.user_id == env.initiator.user_id and row.approver_user_id == env.initiator.user_id
    assert row.required_role is None
    assert row.request_id == env.ctx.request_id and row.project_id == env.ctx.project_id
    assert row.args_hash == args_hash({"priority": "HIGH", "title": "补充登录接口测试"})
    assert event.summary == row.summary == 'Create task "补充登录接口测试"'
    assert event.editable_fields == ["title", "description", "priority", "assigneeIds", "dueDate"]
    # 未配置 expires_in 时取 runtime.yaml 的默认值 15m
    assert timedelta(minutes=15) <= event.expires_at - before < timedelta(minutes=15, seconds=5)
    assert event.expires_at == row.expires_at
    assert env.connector.calls == []


def test_args_hash_ignores_key_order():
    assert args_hash({"a": 1, "b": [1, 2]}) == args_hash({"b": [1, 2], "a": 1})
    assert args_hash({"a": 1}) != args_hash({"a": 2})


async def test_tool_runtime_write_call_only_proposes(env, config):
    """Agent 调用写工具：只生成 HELD 动作，不推送、不调用业务 API。"""
    events = AsyncMock()
    runtime = ToolRuntime(config, {"http": env.connector}, {}, env.service, events, env.usage)

    outcome = await runtime.call(env.ctx, "create_task", {"title": "新任务"})

    assert isinstance(outcome, ToolPendingConfirmation)
    assert env.repo.rows[outcome.action_id].status == "HELD"
    events.publish.assert_not_awaited()  # 复核前不推给前端
    env.events.publish.assert_not_awaited()
    assert env.connector.calls == []


# ---------- confirm ----------


async def test_confirm_executes_once_as_confirmer(env):
    event = await propose_task(env)

    view = await env.service.confirm(event.action_id, env.initiator, None)

    assert view.status == "EXECUTED" and view.result is not None and view.result["issueKey"] == "DEMO-1"
    row = env.repo.rows[event.action_id]
    assert row.status == "EXECUTED" and row.approved_by == env.initiator.user_id and row.executed_at is not None

    [(args, ctx)] = env.connector.calls
    assert args == {"title": "补充登录接口测试"}
    assert ctx.user == env.initiator and ctx.agent_id is None and ctx.agent_run_id is None
    assert ctx.project_id == env.ctx.project_id and ctx.request_id == env.ctx.request_id

    usage = env.usage.record_tool_call.await_args
    assert usage.kwargs["tool_id"] == "create_task" and usage.kwargs["status"] == "SUCCEEDED"
    message = env.conversations.add_message.await_args.kwargs
    assert message["conversation_id"] == env.conversation_id and message["role"] == "ACTION_RESULT"
    assert message["request_id"] == env.ctx.request_id and message["content"].startswith("Executed: ")


async def test_confirm_twice_returns_40905_without_reexecuting(env):
    event = await propose_task(env)
    await env.service.confirm(event.action_id, env.initiator, None)

    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.confirm(event.action_id, env.initiator, None))
    assert len(env.connector.calls) == 1


async def test_concurrent_confirms_execute_once(env):
    event = await propose_task(env)

    results = await asyncio.gather(
        *(env.service.confirm(event.action_id, env.initiator, None) for _ in range(5)), return_exceptions=True
    )

    executed = [r for r in results if not isinstance(r, Exception)]
    rejected = [r for r in results if isinstance(r, AiError) and r.code == ErrorCode.ACTION_ALREADY_HANDLED]
    assert len(executed) == 1 and len(rejected) == 4
    assert len(env.connector.calls) == 1


async def test_only_approver_can_confirm_or_reject(env):
    event = await propose_task(env)
    stranger = UserContext(user_id=uuid4(), username="bob", trace_id="t-2")

    await assert_error(ErrorCode.PROJECT_FORBIDDEN, env.service.confirm(event.action_id, stranger, None))
    await assert_error(ErrorCode.PROJECT_FORBIDDEN, env.service.reject(event.action_id, stranger))
    assert env.repo.rows[event.action_id].status == "PROPOSED"
    assert env.connector.calls == []


async def test_unknown_action_returns_40401(env):
    await assert_error(ErrorCode.NOT_FOUND, env.service.confirm(uuid4(), env.initiator, None))
    await assert_error(ErrorCode.NOT_FOUND, env.service.reject(uuid4(), env.initiator))


async def test_expired_action_returns_41001(env):
    event = await propose_task(env)
    env.repo.rows[event.action_id].expires_at = datetime.now(UTC) - timedelta(seconds=1)

    await assert_error(ErrorCode.ACTION_EXPIRED, env.service.confirm(event.action_id, env.initiator, None))
    assert env.connector.calls == []


async def test_lost_claim_due_to_expiry_returns_41001(env):
    """检查时尚未过期、抢占时恰好过期：以数据库状态为准返回 41001。"""
    event = await propose_task(env)
    row = env.repo.rows[event.action_id]
    original_claim = env.repo.claim_for_execution

    async def expire_then_claim(action_id, **kwargs):
        row.expires_at = datetime.now(UTC) - timedelta(seconds=1)
        return await original_claim(action_id, **kwargs)

    env.repo.claim_for_execution = expire_then_claim
    await assert_error(ErrorCode.ACTION_EXPIRED, env.service.confirm(event.action_id, env.initiator, None))
    assert env.connector.calls == []


async def test_business_error_marks_failed_with_readable_message(env):
    env.connector.error = ToolCallError("Title cannot be blank", status_code=400)
    event = await propose_task(env)

    view = await env.service.confirm(event.action_id, env.initiator, None)

    assert view.status == "FAILED" and view.error_message is not None and "Title cannot be blank" in view.error_message
    row = env.repo.rows[event.action_id]
    assert row.status == "FAILED" and row.error_code == "400"
    usage = env.usage.record_tool_call.await_args.kwargs
    assert usage["status"] == "FAILED" and usage["error_code"] == "400"
    assert env.conversations.add_message.await_args.kwargs["role"] == "ACTION_RESULT"
    # 失败后不能再次确认，避免重复写入
    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.confirm(event.action_id, env.initiator, None))


async def test_unexpected_error_does_not_leave_action_executing(env):
    env.connector.error = RuntimeError("boom")  # type: ignore[assignment]
    event = await propose_task(env)

    with pytest.raises(RuntimeError):
        await env.service.confirm(event.action_id, env.initiator, None)
    assert env.repo.rows[event.action_id].status == "FAILED"


async def test_bookkeeping_failure_keeps_execution_result(env):
    env.usage.record_tool_call.side_effect = RuntimeError("db down")
    env.conversations.add_message.side_effect = RuntimeError("db down")
    event = await propose_task(env)

    view = await env.service.confirm(event.action_id, env.initiator, None)

    assert view.status == "EXECUTED" and env.repo.rows[event.action_id].status == "EXECUTED"


# ---------- editedArgs ----------


async def test_edited_args_are_merged_and_saved(env):
    event = await propose_task(env, priority="LOW")

    view = await env.service.confirm(event.action_id, env.initiator, {"title": "改过的标题", "priority": "URGENT"})

    [(args, _)] = env.connector.calls
    assert args == {"title": "改过的标题", "priority": "URGENT"}
    row = env.repo.rows[event.action_id]
    assert row.args == args and row.args_hash == args_hash(args)
    assert view.summary == 'Create task "改过的标题"'


async def test_non_editable_field_is_rejected(env):
    event = await propose_task(env)

    await assert_error(
        ErrorCode.INVALID_ARGUMENT,
        env.service.confirm(event.action_id, env.initiator, {"stateId": str(uuid4())}),
    )
    assert env.repo.rows[event.action_id].status == "PROPOSED"
    assert env.connector.calls == []


async def test_edited_args_are_revalidated_against_schema(env):
    event = await propose_task(env)

    await assert_error(
        ErrorCode.INVALID_ARGUMENT,
        env.service.confirm(event.action_id, env.initiator, {"priority": "SUPER"}),
    )
    await assert_error(ErrorCode.INVALID_ARGUMENT, env.service.confirm(event.action_id, env.initiator, {"title": ""}))
    assert env.repo.rows[event.action_id].status == "PROPOSED"


# ---------- reject ----------


async def test_reject_then_confirm_returns_40905(env):
    event = await propose_task(env)

    view = await env.service.reject(event.action_id, env.initiator)

    assert view.status == "REJECTED" and env.repo.rows[event.action_id].status == "REJECTED"
    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.confirm(event.action_id, env.initiator, None))
    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.reject(event.action_id, env.initiator))
    assert env.connector.calls == []


async def test_cannot_reject_executed_action(env):
    event = await propose_task(env)
    await env.service.confirm(event.action_id, env.initiator, None)

    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.reject(event.action_id, env.initiator))
    assert env.repo.rows[event.action_id].status == "EXECUTED"


# ---------- held → released / withdrawn ----------


async def test_held_action_is_invisible_until_released(env):
    event = await hold_task(env)
    await assert_error(ErrorCode.NOT_FOUND, env.service.confirm(event.action_id, env.initiator, None))
    env.events.publish.assert_not_awaited()
    assert env.connector.calls == []


async def test_release_restarts_the_expiry_clock(env):
    event = await hold_task(env)
    env.repo.rows[event.action_id].expires_at = datetime.now(UTC) - timedelta(minutes=30)
    before = datetime.now(UTC)

    [released] = await env.service.release([event.action_id])

    assert released.expires_at - before >= timedelta(minutes=15)
    view = await env.service.confirm(event.action_id, env.initiator, None)
    assert view.status == "EXECUTED"


async def test_withdrawn_action_is_never_released_or_executed(env):
    event = await hold_task(env)
    assert await env.service.withdraw([event.action_id], "Conflicts with the requirements") == 1

    assert await env.service.release([event.action_id]) == []
    row = env.repo.rows[event.action_id]
    assert row.status == "WITHDRAWN" and row.error_message == "Conflicts with the requirements"
    env.events.publish.assert_not_awaited()
    await assert_error(ErrorCode.ACTION_ALREADY_HANDLED, env.service.confirm(event.action_id, env.initiator, None))
    assert env.connector.calls == []


async def test_withdraw_open_spares_actions_already_executed(env):
    executed = await propose_task(env)
    await env.service.confirm(executed.action_id, env.initiator, None)
    shown = await propose_task(env, priority="LOW")
    held = await hold_task(env, priority="HIGH")

    assert await env.service.withdraw_open(env.ctx.request_id, "Request cancelled") == 2

    statuses = {i: env.repo.rows[i].status for i in (executed.action_id, shown.action_id, held.action_id)}
    assert statuses == {executed.action_id: "EXECUTED", shown.action_id: "WITHDRAWN", held.action_id: "WITHDRAWN"}
