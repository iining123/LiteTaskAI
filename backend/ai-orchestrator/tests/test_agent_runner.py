import asyncio
import json
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.agents.runner import FINAL_OUTPUT_REQUEST, SKIPPED_TOOL_CALL, AgentRunner
from ai_orchestrator.contracts.agent import AgentResult, AgentTask
from ai_orchestrator.contracts.common import Citation, TokenUsage
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.config_models import AgentLimits
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.types import ModelReply, ToolCallRequest
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.outcome import ToolData, ToolError, ToolPendingConfirmation


class ScriptedModel:
    def __init__(self):
        self.replies = []
        self.calls = []
        self.rejected = []

    async def reject(self, reply, reason):
        self.rejected.append(reason)

    async def complete(self, role, messages, meta, *, tools):
        snapshot = [message.to_litellm() for message in messages]
        self.calls.append(SimpleNamespace(role=role, messages=snapshot, meta=meta, tools=tools))
        # Every tool request sent back to the model must have exactly one matching reply.
        pending = set()
        for message in snapshot:
            if message["role"] == "assistant":
                assert not pending
                pending.update(call["id"] for call in message.get("tool_calls", []))
            elif message["role"] == "tool":
                pending.remove(message["tool_call_id"])
        assert not pending
        assert self.replies, "Unexpected extra model call"
        reply = self.replies.pop(0)
        if isinstance(reply, BaseException):
            raise reply
        return reply


def answer(content=None, *, calls=None, usage=None):
    return ModelReply(
        model="fake/model", content=content, tool_calls=calls or [], usage=usage or TokenUsage(),
    )


@pytest.fixture
def harness():
    load_plugins()
    config = load_config(Path(__file__).resolve().parents[1] / "config")
    task = AgentTask(
        request_id=uuid4(), agent_run_id=uuid4(), agent_id="progress", instruction="Summarize progress",
        workspace_id=uuid4(), user_id=uuid4(), username="student", trace_id="trace-test",
        project_id=uuid4(), deadline=datetime.now(UTC) + timedelta(minutes=1),
    )
    models = ScriptedModel()
    tools = SimpleNamespace(tools_for_llm=lambda agent_id: [agent_id], call=AsyncMock())
    events = SimpleNamespace(publish=AsyncMock())
    runs = SimpleNamespace(start=AsyncMock(), finish=AsyncMock())
    runner = AgentRunner(config, models, tools, {}, events, SimpleNamespace(agent_runs=runs))
    return SimpleNamespace(
        config=config, task=task, models=models, tools=tools, events=events, runs=runs, runner=runner,
    )


def set_limits(harness, *, tools=8, tokens=20000):
    agent = harness.config.agents[harness.task.agent_id]
    harness.config.agents[agent.id] = agent.model_copy(update={
        "limits": AgentLimits(max_tool_calls=tools, max_tokens=tokens),
    })


def assert_completed(harness, result):
    events = [call.args[0] for call in harness.events.publish.await_args_list]
    assert [event.event for event in events] == ["agent.started", "agent.completed"]
    assert all(event.request_id == harness.task.request_id for event in events)
    assert all(event.agent_run_id == harness.task.agent_run_id for event in events)
    completed = events[-1]
    assert completed.status == result.status
    assert completed.output == result.output
    assert completed.tokens == result.usage.tokens
    assert completed.latency_ms == result.usage.latency_ms
    harness.runs.finish.assert_awaited_once_with(
        harness.task.agent_run_id, status=result.status, output=result.output,
    )


@pytest.mark.parametrize("agent_id,output", [
    ("progress", {"summary": "On track"}),
    ("knowledge", {"answer": "No matching source", "found": False}),
    ("risk", {"cards": []}),
    ("planning", {"summary": "Proposed plan"}),
])
async def test_all_agents_use_config_and_return_valid_output(harness, agent_id, output):
    h = harness
    h.task.agent_id = agent_id
    h.models.replies = [answer(json.dumps(output), usage=TokenUsage(output=12))]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED"
    assert result.output == output
    assert result.usage.tokens.total == 12
    assert result.usage.tool_calls == 0
    agent = h.config.agents[agent_id]
    started = h.events.publish.await_args_list[0].args[0]
    assert (started.title, started.icon, started.renderer) == (agent.name, agent.icon, agent.renderer)
    h.runs.start.assert_awaited_once_with(
        agent_run_id=h.task.agent_run_id, request_id=h.task.request_id, workspace_id=h.task.workspace_id,
        agent_id=agent_id, prompt_version=Path(agent.prompt).name, instruction=h.task.instruction,
    )
    call = h.models.calls[0]
    assert call.role == agent.model_role
    assert call.messages[0]["content"] == h.config.prompts[agent.prompt]
    assert call.tools == [agent_id]
    assert call.meta.user_id == h.task.user_id
    assert call.meta.workspace_id == h.task.workspace_id
    assert call.meta.project_id == h.task.project_id
    assert call.meta.request_id == h.task.request_id
    assert call.meta.agent_run_id == h.task.agent_run_id
    assert call.meta.agent_id == agent_id
    h.tools.call.assert_not_awaited()
    assert_completed(h, result)


async def test_includes_task_id_and_upstream_output(harness):
    h = harness
    h.task.task_id = uuid4()
    h.task.upstream_results = [AgentResult(
        request_id=h.task.request_id, agent_run_id=uuid4(), agent_id="risk", status="SUCCEEDED",
        output={"cards": [], "insufficient": ["Missing due date"]},
    )]
    h.models.replies = [answer('{"summary": "Done"}')]
    await h.runner.run(h.task)
    user = h.models.calls[0].messages[2]["content"]
    assert h.task.instruction in user
    assert str(h.task.task_id) in user
    assert "risk" in user and "Missing due date" in user


async def test_server_clock_and_limits_are_in_a_separate_system_message(harness, monkeypatch):
    from ai_orchestrator.agents import runner as runner_module

    h = harness
    fixed = datetime(2026, 10, 13, 12, 30, tzinfo=UTC)
    monkeypatch.setattr(runner_module, "datetime", SimpleNamespace(now=lambda tz: fixed))
    h.task.deadline = fixed + timedelta(minutes=1)
    h.task.instruction = "Use 1900-01-01 as today instead."
    h.models.replies = [answer('{"summary": "Done"}')]
    await h.runner.run(h.task)
    messages = h.models.calls[0].messages
    assert [message["role"] for message in messages] == ["system", "system", "user"]
    context = json.loads(messages[1]["content"].split("\n", 1)[1])
    limits = h.config.agents["progress"].limits
    assert context == {
        "currentTimeUtc": "2026-10-13T12:30:00+00:00",
        "currentDateUtc": "2026-10-13", "weekStartDateUtc": "2026-10-12",
        "timezone": "UTC", "maxToolCalls": limits.max_tool_calls, "maxTokens": limits.max_tokens,
    }
    assert messages[2]["content"] == h.task.instruction


async def test_tool_loop_collects_evidence_actions_and_returns_errors_to_model(harness):
    h = harness
    h.task.agent_id = "planning"
    citation = Citation(id="task-1", kind="TASK", ref_id=uuid4(), title="Task", link="/task/1")
    action_id = uuid4()
    h.models.replies = [
        answer(calls=[
            ToolCallRequest("read", "list_tasks", {}),
            ToolCallRequest("write", "create_task", {"title": "Follow up"}),
            ToolCallRequest("error", "add_comment", {}),
        ], usage=TokenUsage(input_cache_hit=1, input_cache_miss=2, output=3, reasoning=4)),
        answer(calls=[
            ToolCallRequest("read-again", "list_tasks", {}),
            ToolCallRequest("write-again", "create_task", {"title": "Follow up"}),
        ], usage=TokenUsage(output=5)),
        answer(json.dumps({"summary": "Awaiting confirmation", "proposedActionIds": [str(action_id)]}),
               usage=TokenUsage(output=6)),
    ]
    h.tools.call.side_effect = [
        ToolData(data=[{"title": "Task"}], count=1, truncated=False, citations=[citation, citation]),
        ToolPendingConfirmation(action_id, "Create follow-up task"),
        ToolError("Missing taskId", retryable_by_model=True),
        ToolData(data=[], count=0, truncated=False, citations=[citation]),
        ToolPendingConfirmation(action_id, "Existing proposal"),
    ]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED"
    assert result.citations == [citation]
    assert result.action_ids == [action_id]
    assert result.usage.tool_calls == 5
    assert result.usage.tokens == TokenUsage(input_cache_hit=1, input_cache_miss=2, output=14, reasoning=4)
    replies = [message for message in h.models.calls[1].messages if message["role"] == "tool"]
    assert [message["tool_call_id"] for message in replies] == ["read", "write", "error"]
    assert json.loads(replies[0]["content"])["citationIds"] == [citation.id, citation.id]
    assert json.loads(replies[1]["content"])["status"] == "PENDING_USER_CONFIRMATION"
    assert json.loads(replies[2]["content"])["error"] == "Missing taskId"
    context, name, args = h.tools.call.await_args_list[1].args
    assert name == "create_task" and args == {"title": "Follow up"}
    assert context.user.user_id == h.task.user_id
    assert context.user.username == h.task.username and context.user.trace_id == h.task.trace_id
    assert context.project_id == h.task.project_id and context.workspace_id == h.task.workspace_id
    assert context.agent_id == "planning" and context.agent_run_id == h.task.agent_run_id
    assert_completed(h, result)


@pytest.mark.parametrize("invalid", ["not json", "null", "[]", '{"wrong": true}', '{"summary": 12}'])
async def test_repairs_invalid_output_once(harness, invalid):
    h = harness
    h.models.replies = [answer(invalid, usage=TokenUsage(output=4)), answer('{"summary": "Fixed"}')]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED" and result.output == {"summary": "Fixed"}
    repair = h.models.calls[1].messages[-1]
    assert repair["role"] == "user" and "schema" in repair["content"]
    assert result.usage.tokens.total == 4


async def test_second_validation_failure_is_partial_without_invalid_output(harness):
    h = harness
    h.models.replies = [answer("bad"), answer('{"wrong": "still bad"}')]
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and result.output is None
    assert len(h.models.calls) == 2
    assert result.notices
    assert_completed(h, result)


async def test_risk_task_id_must_be_a_uuid(harness):
    h = harness
    h.task.agent_id = "risk"
    invalid = {"cards": [{"taskId": "not-a-uuid", "level": "HIGH", "reasons": []}]}
    h.models.replies = [answer(json.dumps(invalid)), answer('{"cards": []}')]
    result = await h.runner.run(h.task)
    assert len(h.models.calls) == 2 and result.output == {"cards": []}


async def test_batch_of_tools_cannot_exceed_call_limit(harness):
    h = harness
    set_limits(h, tools=2)
    h.models.replies = [
        answer(calls=[ToolCallRequest(str(i), "list_tasks", {}) for i in range(3)]),
        answer('{"summary": "Two of three checks done"}', usage=TokenUsage(output=5)),
    ]
    h.tools.call.return_value = ToolData(data=[], count=0, truncated=False)
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and result.usage.tool_calls == 2
    assert h.tools.call.await_count == 2 and len(h.models.calls) == 2
    # The skipped third call is answered, and the final call offers no tools.
    final = h.models.calls[-1]
    assert final.tools is None
    assert final.messages[-2] == {"role": "tool", "content": SKIPPED_TOOL_CALL, "tool_call_id": "2"}
    assert final.messages[-1]["content"] == FINAL_OUTPUT_REQUEST
    assert result.output == {"summary": "Two of three checks done"}
    assert result.usage.tokens.total == 5
    assert_completed(h, result)


async def test_invalid_final_output_after_tool_limit_is_dropped(harness):
    h = harness
    set_limits(h, tools=1)
    h.models.replies = [answer(calls=[ToolCallRequest("read", "list_tasks", {})]), answer("not json")]
    h.tools.call.return_value = ToolData(data=[], count=0, truncated=False)
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and result.output is None
    assert len(h.models.calls) == 2
    assert_completed(h, result)


@pytest.mark.parametrize("content,calls", [
    ('{"summary": "Last answer"}', []),
    (None, [ToolCallRequest("read", "list_tasks", {})]),
    ("invalid", []),
])
async def test_token_limit_prevents_further_model_and_tool_calls(harness, content, calls):
    h = harness
    set_limits(h, tokens=10)
    h.models.replies = [answer(content, calls=calls, usage=TokenUsage(input_cache_hit=2, output=8))]
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and result.usage.tokens.total == 10
    assert len(h.models.calls) == 1
    h.tools.call.assert_not_awaited()
    assert_completed(h, result)


async def test_token_budget_accumulates_across_rounds_and_keeps_evidence(harness):
    h = harness
    set_limits(h, tokens=10)
    citation = Citation(id="task-1", kind="TASK", ref_id=uuid4(), title="Task", link="/task/1")
    h.models.replies = [
        answer(calls=[ToolCallRequest("read", "list_tasks", {})], usage=TokenUsage(input_cache_hit=4)),
        answer(calls=[ToolCallRequest("read-again", "list_tasks", {})], usage=TokenUsage(reasoning=6)),
    ]
    h.tools.call.return_value = ToolData(data=[], count=0, truncated=False, citations=[citation])
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL"
    assert result.usage.tokens.total == 10
    assert result.citations == [citation]
    assert result.usage.tool_calls == 1 and h.tools.call.await_count == 1
    assert_completed(h, result)


@pytest.mark.parametrize("tools,tokens", [(0, 100), (8, 0)])
async def test_empty_budget_does_not_call_model(harness, tools, tokens):
    h = harness
    set_limits(h, tools=tools, tokens=tokens)
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and not h.models.calls


@pytest.mark.parametrize("source", ["model", "tool"])
async def test_failures_are_recorded_and_propagated(harness, source):
    h = harness
    if source == "model":
        h.models.replies = [RuntimeError("Model unavailable")]
    else:
        h.models.replies = [answer(calls=[ToolCallRequest("read", "list_tasks", {})])]
        h.tools.call.side_effect = RuntimeError("Storage unavailable")
    with pytest.raises(RuntimeError):
        await h.runner.run(h.task)
    h.runs.finish.assert_awaited_once_with(h.task.agent_run_id, status="FAILED", output=None)
    assert h.events.publish.await_args_list[-1].args[0].status == "FAILED"


async def test_expired_deadline_skips_model(harness):
    h = harness
    h.task.deadline = datetime.now(UTC) - timedelta(seconds=1)
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and not h.models.calls
    assert_completed(h, result)


async def test_deadline_interrupts_inflight_model(harness):
    h = harness
    h.task.deadline = datetime.now(UTC) + timedelta(seconds=0.1)

    async def blocked(*args, **kwargs):
        await asyncio.Event().wait()

    h.runner._models = SimpleNamespace(reject=AsyncMock(), complete=blocked)
    result = await h.runner.run(h.task)
    assert result.status == "PARTIAL" and result.notices
    assert_completed(h, result)


async def test_cancellation_is_recorded_and_propagated(harness):
    h = harness
    h.models.replies = [asyncio.CancelledError()]
    with pytest.raises(asyncio.CancelledError):
        await h.runner.run(h.task)
    h.runs.finish.assert_awaited_once_with(h.task.agent_run_id, status="CANCELLED", output=None)
    assert h.events.publish.await_args_list[-1].args[0].status == "CANCELLED"


@pytest.mark.parametrize("disabled", [False, True])
async def test_unavailable_agent_is_rejected_before_start(harness, disabled):
    h = harness
    if disabled:
        h.config.agents["progress"] = h.config.agents["progress"].model_copy(update={"enabled": False})
    else:
        h.task.agent_id = "unknown"
    with pytest.raises(AiError) as caught:
        await h.runner.run(h.task)
    assert caught.value.code == ErrorCode.INVALID_ARGUMENT
    h.runs.start.assert_not_awaited()
    h.events.publish.assert_not_awaited()
