"""Memory spec 3.4, 3.5, 10 and the conversation endpoints: how the memory plugs into the main flow."""

import asyncio
from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import httpx
import pytest
from fastapi import FastAPI

from ai_orchestrator.api.conversations import router as conversations_router
from ai_orchestrator.api.errors import install_error_handlers
from ai_orchestrator.context.base import HistoryMessage, MemoryContext, MemoryDeps, context_strategies
from ai_orchestrator.context.history import chat_history
from ai_orchestrator.context.summary import SummaryStrategy
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.config_models import MemoryConfig
from ai_orchestrator.core.errors import ConfigError
from ai_orchestrator.identity.gateway_headers import GatewayHeadersIdentity
from ai_orchestrator.model_gateway.types import ModelReply
from ai_orchestrator.orchestration.planners.base import PlannerState
from ai_orchestrator.orchestration.planners.llm_planner import LlmPlanner
from tests.test_config import CONFIG_DIR, _copy_with
from tests.test_p1_orchestration import body, setup  # noqa: F401 - setup is a fixture

NOTES = "Conversation notes (...):\nGeneral requirements:\n- Keep answers short"
RECENT = [HistoryMessage("user", "Earlier question", 3), HistoryMessage("assistant", "Earlier answer", 3)]


def fake_context():
    memory = MemoryContext(NOTES, list(RECENT), notes_version=4)
    trimmed = MemoryContext(NOTES, RECENT[1:], notes_version=4)
    return SimpleNamespace(
        build=AsyncMock(return_value=memory), trim=Mock(return_value=trimmed), after_turn=AsyncMock(),
    ), memory, trimmed


async def drain(orchestrator):
    await asyncio.gather(*list(orchestrator._tasks._tasks), return_exceptions=True)


async def test_auto_mode_builds_trims_and_updates_after_completion(setup):  # noqa: F811
    s = setup
    context, memory, trimmed = fake_context()
    s.o._context = context
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    await drain(s.o)

    scope, budget = context.build.call_args.args
    request = s.requests.rows[rid]
    assert (scope.request_id, scope.conversation_id, scope.started_at) == (rid, request.conversation_id,
                                                                          request.started_at)
    history = s.o._config.budget.profiles["default"].history_tokens
    assert scope.trace_id == "trace-test" and budget == history
    assert s.o._intent.classify.call_args.args[1] is memory
    assert context.trim.call_args.args == (memory, history)
    assert s.o._planner.decide.call_args.args[0].memory is trimmed
    assert s.o._synthesizer.run.call_args.kwargs["memory"] is trimmed
    turn = context.after_turn.call_args.args[0]
    assert turn.scope == scope and turn.mode == "RISK_ANALYSIS" and turn.status == "SUCCEEDED"
    assert turn.token_budget == history  # the budget the whiteboard was trimmed to
    assert s.requests.rows[rid].state == "COMPLETED"


async def test_direct_mode_turn_has_no_mode(setup):  # noqa: F811
    s = setup
    context, memory, _ = fake_context()
    s.o._context = context
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    await drain(s.o)
    context.trim.assert_not_called()
    assert s.o._synthesizer.run.call_args.kwargs["memory"] is memory
    assert context.after_turn.call_args.args[0].mode is None


async def test_failed_or_cancelled_requests_do_not_update_memory(setup):  # noqa: F811
    s = setup
    context, _, _ = fake_context()
    s.o._context = context
    s.o._synthesizer.run.side_effect = RuntimeError("synthesis broke")
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    await drain(s.o)
    assert s.requests.rows[rid].state == "FAILED"
    context.after_turn.assert_not_called()


async def test_memory_update_failure_never_touches_the_request(setup):  # noqa: F811
    s = setup
    context, _, _ = fake_context()
    context.after_turn.side_effect = RuntimeError("bug in the plugin")
    s.o._context = context
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    await drain(s.o)
    assert s.requests.rows[rid].state == "COMPLETED" and s.events[-1].event == "done"


def test_notes_go_first_as_a_system_message():
    messages = chat_history(MemoryContext(NOTES, list(RECENT)))
    assert [(m.role, m.content) for m in messages] == [
        ("system", NOTES), ("user", "Earlier question"), ("assistant", "Earlier answer"),
    ]
    assert [m.role for m in chat_history(MemoryContext(None, list(RECENT)))] == ["user", "assistant"]


async def test_planner_payload_carries_the_notes_separately():
    import json

    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(
        return_value=ModelReply("fake", json.dumps({"dispatch": [], "finish": True}))))
    state = PlannerState("CHAT", "so how much budget is left?", MemoryContext(NOTES, list(RECENT)),
                         [SimpleNamespace(id="risk", description="Risk")], [], 100, 3, 1)
    meta = SimpleNamespace(request_id=uuid4(), agent_id=None)
    await LlmPlanner(models, "JSON").decide(state, meta)
    payload = json.loads(models.complete.call_args.args[1][1].content)
    assert payload["conversationNotes"] == NOTES
    assert payload["history"] == [{"role": "user", "content": "Earlier question"},
                                  {"role": "assistant", "content": "Earlier answer"}]
    # Prefix caching (memory spec 3.6): what stays the same first, the user's message and results after.
    keys = list(payload)
    assert keys[:3] == ["conversationNotes", "history", "availableAgents"]
    assert keys.index("userMessage") > keys.index("history") and keys.index("results") > keys.index("userMessage")


# ---------- configuration (memory spec 10) ----------


def test_repository_config_uses_summary_and_builds_it():
    config = load_config(CONFIG_DIR)
    rt = config.runtime
    assert rt.context_strategy == "summary" and rt.memory == MemoryConfig()
    assert rt.prompts.memory == "prompts/memory.v2.md" and "memory" in config.models.roles
    assert config.budget.profiles["default"].history_tokens == 30000 and config.budget.billing_hold_tokens == 300000
    assert {rt.prompts.intent, rt.prompts.planner, rt.prompts.synthesis} == {
        "prompts/intent.v2.md", "prompts/planner.v2.md", "prompts/synthesis.v2.md"}
    strategy = context_strategies.get("summary")(MemoryDeps(
        messages=None, memories=None, requests=None, models=None, tracer=None,  # type: ignore[arg-type]
        config=rt.memory, prompt=config.prompts[rt.prompts.memory], schema=config.schemas[rt.memory.notes_schema],
    ))
    assert isinstance(strategy, SummaryStrategy)


def test_summary_without_its_prompt_or_model_refuses_to_start(tmp_path):
    def no_prompt(runtime):
        del runtime["prompts"]["memory"]

    with pytest.raises(ConfigError, match="prompts.memory"):
        load_config(_copy_with(tmp_path / "a", "runtime.yaml", no_prompt))

    def no_role(models):
        del models["roles"]["memory"]

    with pytest.raises(ConfigError, match="'memory'"):
        load_config(_copy_with(tmp_path / "b", "models.yaml", no_role))


def test_switching_back_to_truncate_needs_no_memory_settings(tmp_path):
    def fallback(runtime):
        runtime["context_strategy"] = "truncate"
        del runtime["prompts"]["memory"]
        del runtime["memory"]

    config = load_config(_copy_with(tmp_path, "runtime.yaml", fallback))
    assert config.runtime.context_strategy == "truncate" and config.runtime.prompts.memory is None


# ---------- conversation endpoints ----------


def conversation_app(user_id, conversations):
    app = FastAPI()
    install_error_handlers(app)
    app.include_router(conversations_router)
    workspace = uuid4()
    app.state.container = SimpleNamespace(
        identity=GatewayHeadersIdentity(),
        project_access=SimpleNamespace(require=AsyncMock(return_value=SimpleNamespace(workspace_id=workspace))),
        repos=SimpleNamespace(conversations=conversations),
    )
    return app, workspace


async def test_list_conversations_and_messages():
    user_id, project_id = uuid4(), uuid4()
    now = datetime.now(UTC)
    conversation = SimpleNamespace(id=uuid4(), user_id=user_id, project_id=project_id, workspace_id=None,
                                   title="Risks", last_message_at=now)
    message = SimpleNamespace(id=uuid4(), role="USER", content="Hi", request_id=uuid4(), created_at=now)
    conversations = SimpleNamespace(
        list_for_user=AsyncMock(return_value=[conversation]),
        get=AsyncMock(return_value=conversation),
        list_messages=AsyncMock(return_value=[message]),
        # The message endpoint restores agent runs and citations; this message has none.
        execution_history=AsyncMock(return_value={}),
    )
    app, workspace = conversation_app(user_id, conversations)
    conversation.workspace_id = workspace
    headers = {"X-Auth-Source": "gateway", "X-User-Id": str(user_id), "X-Trace-Id": "t"}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
        listed = await client.get("/api/v1/ai/conversations", params={"project_id": str(project_id)},
                                  headers=headers)  # query parameters are snake_case, as in the usage API
        assert listed.status_code == 200
        assert listed.json() == [{"conversationId": str(conversation.id), "projectId": str(project_id),
                                  "title": "Risks", "lastMessageAt": now.isoformat().replace("+00:00", "Z")}]
        assert conversations.list_for_user.call_args.kwargs["workspace_id"] == workspace
        messages = await client.get(f"/api/v1/ai/conversations/{conversation.id}/messages", headers=headers)
        assert messages.status_code == 200 and messages.json()[0]["content"] == "Hi"
        assert messages.json()[0]["messageId"] == str(message.id)

        other = {**headers, "X-User-Id": str(uuid4())}
        hidden = await client.get(f"/api/v1/ai/conversations/{conversation.id}/messages", headers=other)
        assert hidden.status_code == 404
