"""Exercise real P2 modules and Tool Runtime with fake external dependencies."""

import json
import sys
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.agents.runner import AgentRunner
from ai_orchestrator.contracts.agent import AgentTask
from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.contracts.sse_events import ActionProposal
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.errors import ToolCallError
from ai_orchestrator.tools.outbound_auth.forward_user_headers import ForwardUserHeaders
from ai_orchestrator.tools.runtime import ToolRuntime


def provider_reply(content=None, *, calls=()):
    return SimpleNamespace(
        usage={"prompt_tokens": 10, "completion_tokens": 7,
               "prompt_cache_hit_tokens": 3, "prompt_cache_miss_tokens": 7,
               "completion_tokens_details": {"reasoning_tokens": 2}},
        choices=[SimpleNamespace(message=SimpleNamespace(
            content=content,
            tool_calls=[SimpleNamespace(
                id=call_id, function=SimpleNamespace(name=name, arguments=json.dumps(args)),
            ) for call_id, name, args in calls],
        ))],
    )


@pytest.fixture
def harness(monkeypatch):
    load_plugins()
    config = load_config(Path(__file__).resolve().parents[1] / "config")
    provider = SimpleNamespace(acompletion=AsyncMock())
    monkeypatch.setitem(sys.modules, "litellm", provider)
    events = SimpleNamespace(publish=AsyncMock())
    usage = SimpleNamespace(record_model_call=AsyncMock(), record_tool_call=AsyncMock())
    runs = SimpleNamespace(start=AsyncMock(), finish=AsyncMock())
    connector = SimpleNamespace(invoke=AsyncMock())
    actions = SimpleNamespace(propose=AsyncMock(), confirm=AsyncMock())
    models = ModelGateway(config.models, usage)
    tools = ToolRuntime(
        config, {"http": connector}, {"forward_user_headers": ForwardUserHeaders()},
        actions, events, usage,
    )
    runner = AgentRunner(config, models, tools, {}, events, SimpleNamespace(agent_runs=runs))
    task = AgentTask(
        request_id=uuid4(), agent_run_id=uuid4(), agent_id="progress", instruction="Summarize tasks",
        workspace_id=uuid4(), user_id=uuid4(), username="Student", trace_id="integration-test",
        project_id=uuid4(), deadline=datetime.now(UTC) + timedelta(minutes=1),
    )
    return SimpleNamespace(
        config=config, provider=provider, events=events, usage=usage, runs=runs,
        connector=connector, actions=actions, models=models, tools=tools, runner=runner, task=task,
    )


def event_names(harness):
    return [call.args[0].event for call in harness.events.publish.await_args_list]


def last_tool_message(harness, model_call_index=-1):
    messages = harness.provider.acompletion.await_args_list[model_call_index].kwargs["messages"]
    return next(message for message in reversed(messages) if message["role"] == "tool")


async def test_read_round_trip_preserves_protocol_identity_evidence_and_usage(harness):
    h = harness
    issue_id = uuid4()
    citation_id = f"task-{issue_id}"
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("call-read", "list_tasks", {})]),
        provider_reply(json.dumps({"summary": "One task observed", "changes": [
            {"text": "The task is in progress", "citationIds": [citation_id]},
        ]})),
    ]
    h.connector.invoke.return_value = {"data": {"items": [{
        "id": str(issue_id), "title": "Implement API", "state": {"name": "Doing", "category": "STARTED"},
        "assignees": [], "noise": "This field should not reach the model",
    }]}}
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED"
    assert result.usage.tool_calls == 1
    assert result.usage.tokens == TokenUsage(input_cache_hit=6, input_cache_miss=14, output=10, reasoning=4)
    assert [citation.id for citation in result.citations] == [citation_id]
    assert result.citations[0].link == f"/projects/{h.task.project_id}/board?issue={issue_id}"
    assert event_names(h) == ["agent.started", "tool.called", "tool.completed", "agent.completed"]

    tool_reply = last_tool_message(h)
    assert tool_reply["tool_call_id"] == "call-read"
    payload = json.loads(tool_reply["content"])
    assert payload["citationIds"] == [citation_id]
    assert payload["data"][0]["state.category"] == "STARTED"
    assert "noise" not in payload["data"][0]
    messages = h.provider.acompletion.await_args_list[1].kwargs["messages"]
    assistant = next(message for message in messages if message["role"] == "assistant")
    assert assistant["tool_calls"][0] == {
        "id": "call-read", "type": "function", "function": {"name": "list_tasks", "arguments": "{}"},
    }
    specs = h.provider.acompletion.await_args_list[0].kwargs["tools"]
    assert {spec["function"]["name"] for spec in specs} == set(h.config.agents["progress"].tools)

    tool, service, auth, args, context = h.connector.invoke.await_args.args
    assert tool.id == "list_tasks" and service.name == "core-service" and args == {}
    assert context.agent_run_id == h.task.agent_run_id and context.request_id == h.task.request_id
    assert context.workspace_id == h.task.workspace_id and context.project_id == h.task.project_id
    headers = auth.headers(context)
    assert headers["X-User-Id"] == str(h.task.user_id) and headers["X-Trace-Id"] == h.task.trace_id
    assert h.usage.record_model_call.await_count == 2
    h.usage.record_tool_call.assert_awaited_once()
    tool_usage = h.usage.record_tool_call.await_args
    assert tool_usage.args[0] == context and tool_usage.kwargs["status"] == "SUCCEEDED"
    for call in h.usage.record_model_call.await_args_list:
        meta = call.args[0]
        assert meta.agent_run_id == h.task.agent_run_id and meta.user_id == h.task.user_id
        assert meta.workspace_id == h.task.workspace_id and meta.project_id == h.task.project_id
    h.runs.finish.assert_awaited_once_with(h.task.agent_run_id, status="SUCCEEDED", output=result.output)


async def test_knowledge_source_round_trip_without_invented_snippet(harness):
    h = harness
    h.task.agent_id = "knowledge"
    source_id = uuid4()
    citation_id = f"document-{source_id}"
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("call-ask", "ask_project_documents", {"question": "Login requirements?"})]),
        provider_reply(json.dumps({"answer": "MFA is required", "found": True,
                                   "sources": [{"citationId": citation_id}]})),
    ]
    h.connector.invoke.return_value = {"data": {
        "answer": "MFA is required", "sources": [{"sourceId": str(source_id), "title": "Requirements.pdf"}],
    }}
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED" and result.output["found"]
    assert result.output["sources"] == [{"citationId": citation_id}]
    assert result.citations[0].snippet is None
    assert json.loads(last_tool_message(h)["content"])["citationIds"] == [citation_id]
    assert h.connector.invoke.await_args.args[1].name == "ai-service"


@pytest.mark.parametrize("invalid_first", [False, True])
async def test_write_proposal_never_reaches_business_connector(harness, invalid_first):
    h = harness
    h.task.agent_id = "planning"
    action_id = uuid4()
    valid_args = {"title": "Follow up", "priority": "HIGH"}
    responses = []
    if invalid_first:
        responses.append(provider_reply(calls=[("bad", "create_task", {"title": "Follow up", "priority": "BAD"})]))
    responses.extend([
        provider_reply(calls=[("propose", "create_task", valid_args)]),
        provider_reply(json.dumps({"summary": "Awaiting your confirmation", "proposedActionIds": [str(action_id)]})),
    ])
    h.provider.acompletion.side_effect = responses
    h.actions.propose.return_value = ActionProposal(
        request_id=h.task.request_id, action_id=action_id, tool_id="create_task",
        summary="Create follow-up task", args=valid_args,
        expires_at=datetime.now(UTC) + timedelta(minutes=15),
    )
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED" and result.action_ids == [action_id]
    assert result.usage.tool_calls == (2 if invalid_first else 1)
    # The proposal is held for review; it reaches the user only when the orchestrator releases it.
    assert event_names(h) == ["agent.started", "agent.completed"]
    h.connector.invoke.assert_not_awaited()
    h.actions.confirm.assert_not_awaited()
    h.actions.propose.assert_awaited_once()
    context, tool_id, args = h.actions.propose.await_args.args
    assert context.user.user_id == h.task.user_id and tool_id == "create_task" and args == valid_args
    tool_reply = last_tool_message(h)
    assert tool_reply["tool_call_id"] == "propose"
    assert json.loads(tool_reply["content"])["status"] == "PENDING_USER_CONFIRMATION"
    if invalid_first:
        rejection = json.loads(last_tool_message(h, 1)["content"])
        assert "error" in rejection
    # Proposal execution usage belongs to P4 after confirmation, not this run.
    h.usage.record_tool_call.assert_not_awaited()


async def test_progress_cannot_call_a_write_even_when_model_requests_it(harness):
    h = harness
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("unauthorized", "create_task", {"title": "Unexpected write"})]),
        provider_reply('{"summary":"No write was performed","insufficient":["Tool not allowed"]}'),
    ]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED" and not result.action_ids
    assert "error" in json.loads(last_tool_message(h)["content"])
    h.connector.invoke.assert_not_awaited()
    h.actions.propose.assert_not_awaited()
    assert event_names(h) == ["agent.started", "agent.completed"]


async def test_business_failure_returns_to_model_with_failed_tool_usage(harness):
    h = harness
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("read", "list_tasks", {})]),
        provider_reply('{"summary":"Progress unavailable","insufficient":["Task service failed"]}'),
    ]
    h.connector.invoke.side_effect = ToolCallError("Permission denied", status_code=403, retryable=False)
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED" and result.output["insufficient"]
    assert not result.citations
    h.connector.invoke.assert_awaited_once()
    tool_usage = h.usage.record_tool_call.await_args.kwargs
    assert tool_usage["status"] == "FAILED" and tool_usage["error_code"] == "403"
    completed = h.events.publish.await_args_list[2].args[0]
    assert completed.event == "tool.completed" and completed.status == "FAILED"
    assert json.loads(last_tool_message(h)["content"])["error"] == "Permission denied"


async def test_nonstreaming_fallback_records_each_attempt_without_duplicate_execution(harness):
    h = harness
    role = h.config.models.roles["agent"]
    h.config.models.roles["agent"] = role.model_copy(update={"fallbacks": ["fake/backup"]})
    h.provider.acompletion.side_effect = [ConnectionError("Primary down"), provider_reply('{"summary":"Ready"}')]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED"
    assert result.usage.tokens.total == 17
    assert [call.kwargs["model"] for call in h.provider.acompletion.await_args_list] == [role.primary, "fake/backup"]
    assert [call.kwargs["status"] for call in h.usage.record_model_call.await_args_list] == ["FAILED", "SUCCEEDED"]
    h.runs.start.assert_awaited_once()
    h.runs.finish.assert_awaited_once()
    assert event_names(h) == ["agent.started", "agent.completed"]


async def test_all_provider_failures_end_agent_as_failed(harness):
    h = harness
    h.provider.acompletion.side_effect = ConnectionError("Provider unavailable")
    with pytest.raises(AiError) as caught:
        await h.runner.run(h.task)
    assert caught.value.code == ErrorCode.UPSTREAM_UNAVAILABLE
    h.runs.finish.assert_awaited_once_with(h.task.agent_run_id, status="FAILED", output=None)
    assert h.events.publish.await_args_list[-1].args[0].status == "FAILED"
    assert h.usage.record_model_call.await_args.kwargs["status"] == "FAILED"
    h.connector.invoke.assert_not_awaited()


async def test_json_mode_uses_existing_gateway_contract(harness):
    h = harness
    h.provider.acompletion.return_value = provider_reply('{"mode":"CHAT"}')
    meta = ModelCallMeta(
        request_id=h.task.request_id, user_id=h.task.user_id,
        workspace_id=h.task.workspace_id, project_id=h.task.project_id,
    )
    reply = await h.models.complete(
        "planner", [ChatMessage(role="user", content="Choose a mode")], meta, json_output=True,
    )
    assert json.loads(reply.content) == {"mode": "CHAT"}
    assert h.provider.acompletion.await_args.kwargs["response_format"] == {"type": "json_object"}
    assert h.provider.acompletion.await_args.kwargs["tools"] is None
    h.usage.record_model_call.assert_awaited_once()


@pytest.mark.parametrize("raw,reason", [
    ('{"projectId": ', "not valid JSON"),
    ('["not", "an", "object"]', "must be a JSON object"),
])
async def test_malformed_tool_arguments_go_back_to_model_instead_of_failing(harness, raw, reason):
    h = harness
    malformed = provider_reply(calls=[("call-bad", "list_tasks", {})])
    malformed.choices[0].message.tool_calls[0].function.arguments = raw
    h.provider.acompletion.side_effect = [malformed, provider_reply(json.dumps({"summary": "No data"}))]
    result = await h.runner.run(h.task)
    assert result.status == "SUCCEEDED"
    assert result.usage.tool_calls == 1
    h.connector.invoke.assert_not_awaited()
    tool_reply = last_tool_message(h)
    assert tool_reply["tool_call_id"] == "call-bad"
    assert reason in json.loads(tool_reply["content"])["error"]
    assert [call.kwargs["status"] for call in h.usage.record_model_call.await_args_list] == ["SUCCEEDED"] * 2
