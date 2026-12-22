"""P3 PostgreSQL persistence acceptance tests.

Set TEST_DATABASE_URL to a dedicated PostgreSQL database.  Every test receives a
random schema, so the suite never truncates another developer's data.
"""

import asyncio
import os
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
import pytest_asyncio
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.model_gateway.types import ModelCallMeta
from ai_orchestrator.persistence.models import (
    ActionProposalRow,
    AgentRun,
    AiRequest,
    Base,
    Conversation,
    Message,
    RequestTransition,
    UsageRecord,
)
from ai_orchestrator.persistence.repositories.actions import ActionsRepository
from ai_orchestrator.persistence.repositories.agent_runs import AgentRunsRepository
from ai_orchestrator.persistence.repositories.conversations import ConversationsRepository
from ai_orchestrator.persistence.repositories.requests import RequestsRepository
from ai_orchestrator.persistence.repositories.trace import TraceRepository
from ai_orchestrator.persistence.repositories.usage import UsageRepository
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.usage.recorder import UsageRecorder


@pytest_asyncio.fixture
async def database():
    url = os.environ.get("TEST_DATABASE_URL")
    if not url:
        pytest.skip("Set TEST_DATABASE_URL to run PostgreSQL persistence acceptance tests")

    schema = "test_admission_" + uuid4().hex
    admin = create_async_engine(url)
    async with admin.begin() as connection:
        await connection.execute(text(f'CREATE SCHEMA "{schema}"'))
    engine = create_async_engine(url, connect_args={"server_settings": {"search_path": schema}})
    try:
        async with engine.begin() as connection:
            await connection.run_sync(Base.metadata.create_all)
        yield async_sessionmaker(engine, expire_on_commit=False)
    finally:
        await engine.dispose()
        async with admin.begin() as connection:
            await connection.execute(text(f'DROP SCHEMA "{schema}" CASCADE'))
        await admin.dispose()


def admission_args(*, user_id: UUID, workspace_id: UUID, project_id: UUID, client_request_id: UUID) -> dict:
    return {
        "client_request_id": client_request_id,
        "user_id": user_id,
        "workspace_id": workspace_id,
        "project_id": project_id,
        "conversation_id": None,
        "message": "Summarise the current project risk.",
        "message_tokens": 7,
        "task_id": None,
        "requested_agent_id": None,
        "budget": {"maxTokens": 400},
        "reservation_id": "reservation-1",
    }


async def table_count(sessions, model) -> int:
    async with sessions() as session:
        return await session.scalar(select(func.count()).select_from(model)) or 0


@pytest.mark.asyncio
async def test_admit_is_idempotent_and_creates_a_linked_user_message(database):
    user_id, workspace_id, project_id, client_request_id = [uuid4() for _ in range(4)]
    repository = RequestsRepository(database)
    args = admission_args(
        user_id=user_id,
        workspace_id=workspace_id,
        project_id=project_id,
        client_request_id=client_request_id,
    )

    first = await repository.admit(**args)
    second = await repository.admit(**args)

    assert first.created is True
    assert second.created is False
    assert first.request.id == second.request.id
    assert first.request.state == "ADMITTED"
    assert await table_count(database, Conversation) == 1
    assert await table_count(database, AiRequest) == 1
    assert await table_count(database, Message) == 1
    assert await table_count(database, RequestTransition) == 1

    async with database() as session:
        log = await session.scalar(select(RequestTransition))
        assert log is not None
        assert (log.request_id, log.from_state, log.to_state) == (first.request.id, None, "ADMITTED")
        message = await session.scalar(select(Message))
        assert message is not None
        assert message.conversation_id == first.request.conversation_id
        assert message.request_id == first.request.id
        assert message.role == "USER"


@pytest.mark.asyncio
async def test_concurrent_admission_rolls_back_losing_conversation_and_message_writes(database):
    user_id, workspace_id, project_id, client_request_id = [uuid4() for _ in range(4)]
    args = admission_args(
        user_id=user_id,
        workspace_id=workspace_id,
        project_id=project_id,
        client_request_id=client_request_id,
    )

    results = await asyncio.gather(*(RequestsRepository(database).admit(**args) for _ in range(8)))

    assert sum(result.created for result in results) == 1
    assert len({result.request.id for result in results}) == 1
    assert await table_count(database, Conversation) == 1
    assert await table_count(database, AiRequest) == 1
    assert await table_count(database, Message) == 1
    assert await table_count(database, RequestTransition) == 1


@pytest.mark.asyncio
async def test_idempotency_key_is_scoped_to_the_user(database):
    workspace_id, project_id, client_request_id = [uuid4() for _ in range(3)]
    repository = RequestsRepository(database)
    first = await repository.admit(
        **admission_args(
            user_id=uuid4(),
            workspace_id=workspace_id,
            project_id=project_id,
            client_request_id=client_request_id,
        )
    )
    second = await repository.admit(
        **admission_args(
            user_id=uuid4(),
            workspace_id=workspace_id,
            project_id=project_id,
            client_request_id=client_request_id,
        )
    )

    assert first.created is True
    assert second.created is True
    assert first.request.id != second.request.id
    assert await table_count(database, AiRequest) == 2


@pytest.mark.asyncio
async def test_admit_rejects_a_conversation_outside_the_callers_scope_without_writes(database):
    owner_id, caller_id, workspace_id, project_id = [uuid4() for _ in range(4)]
    conversations = ConversationsRepository(database)
    conversation = await conversations.create(
        user_id=owner_id,
        workspace_id=workspace_id,
        project_id=project_id,
        title="Private conversation",
    )
    args = admission_args(
        user_id=caller_id,
        workspace_id=workspace_id,
        project_id=project_id,
        client_request_id=uuid4(),
    )
    args["conversation_id"] = conversation.id

    with pytest.raises(AiError) as exc_info:
        await RequestsRepository(database).admit(**args)

    assert exc_info.value.code == ErrorCode.PROJECT_FORBIDDEN
    assert await table_count(database, Conversation) == 1
    assert await table_count(database, AiRequest) == 0
    assert await table_count(database, Message) == 0


@pytest.mark.asyncio
async def test_other_p3_repositories_persist_the_request_lifecycle(database):
    user_id, workspace_id, project_id, client_request_id = [uuid4() for _ in range(4)]
    request = (
        await RequestsRepository(database).admit(
            **admission_args(
                user_id=user_id,
                workspace_id=workspace_id,
                project_id=project_id,
                client_request_id=client_request_id,
            )
        )
    ).request

    conversations = ConversationsRepository(database)
    await conversations.add_message(
        conversation_id=request.conversation_id,
        workspace_id=workspace_id,
        role="ASSISTANT",
        content="Risk summary generated.",
        tokens=4,
        request_id=request.id,
    )
    assert [message.role for message in await conversations.recent_messages(request.conversation_id)] == [
        "USER",
        "ASSISTANT",
    ]

    run_id = uuid4()
    runs = AgentRunsRepository(database)
    await runs.start(
        agent_run_id=run_id,
        request_id=request.id,
        workspace_id=workspace_id,
        agent_id="risk",
        prompt_version="risk.v1.md",
    )
    await runs.finish(run_id, status="SUCCEEDED", output={"severity": "medium"})
    run = (await runs.list_for_request(request.id))[0]
    assert run.status == "SUCCEEDED"
    assert run.output == {"severity": "medium"}
    assert run.finished_at is not None

    usage_repository = UsageRepository(database)
    recorder = UsageRecorder(usage_repository)
    await recorder.record_model_call(
        ModelCallMeta(
            request_id=request.id,
            agent_run_id=run_id,
            user_id=user_id,
            workspace_id=workspace_id,
            project_id=project_id,
            agent_id="risk",
        ),
        model="deepseek/deepseek-chat",
        tokens=TokenUsage(input_cache_hit=3, input_cache_miss=5, output=8, reasoning=2),
        latency_ms=12,
        status="SUCCEEDED",
    )
    await recorder.record_tool_call(
        ToolCallContext(
            request_id=request.id,
            user=UserContext(user_id=user_id, username="demo-user", trace_id="trace-1"),
            workspace_id=workspace_id,
            project_id=project_id,
            agent_id="risk",
            agent_run_id=run_id,
        ),
        tool_id="list_tasks",
        latency_ms=34,
        status="FAILED",
        error_code="503",
    )
    model_usage, tool_usage = await usage_repository.list_for_request(request.id)
    assert (model_usage.kind, model_usage.model, model_usage.provider) == (
        "MODEL",
        "deepseek/deepseek-chat",
        "deepseek",
    )
    assert (
        model_usage.input_cache_hit_tokens,
        model_usage.input_cache_miss_tokens,
        model_usage.output_tokens,
        model_usage.reasoning_tokens,
    ) == (3, 5, 8, 2)
    assert (tool_usage.kind, tool_usage.tool_id, tool_usage.error_code) == ("TOOL", "list_tasks", "503")

    now = datetime.now(UTC)
    actions = ActionsRepository(database)
    action = await actions.create(
        request_id=request.id,
        user_id=user_id,
        workspace_id=workspace_id,
        project_id=project_id,
        tool_id="create_task",
        args={"title": "Follow up"},
        args_hash="hash",
        summary="Create a follow-up task",
        confirm_by="manager",
        approver_user_id=user_id,
        required_role="MANAGER",
        expires_at=now + timedelta(minutes=5),
    )
    assert action.status == "HELD"
    assert not await actions.claim_for_execution(
        action.id, approved_by=user_id, args={"title": "Follow up"}, args_hash="hash", now=now
    )  # held actions cannot be executed before review releases them
    [released] = await actions.release([action.id], {action.id: now + timedelta(minutes=5)})
    assert released.status == "PROPOSED"
    claims = await asyncio.gather(
        *(
            ActionsRepository(database).claim_for_execution(
                action.id,
                approved_by=user_id,
                args={"title": "Follow up"},
                args_hash="hash",
                now=now,
            )
            for _ in range(6)
        )
    )
    assert claims.count(True) == 1
    await actions.mark_executed(action.id, result={"taskId": "task-1"}, now=now)
    stored_action = await actions.get(action.id)
    assert stored_action is not None
    assert stored_action.status == "EXECUTED"
    assert stored_action.result == {"taskId": "task-1"}
    assert await table_count(database, ActionProposalRow) == 1
    assert await table_count(database, AgentRun) == 1


async def test_agent_run_keeps_the_instruction_it_received(database):
    user_id, workspace_id, project_id = uuid4(), uuid4(), uuid4()
    request = (
        await RequestsRepository(database).admit(
            **admission_args(
                user_id=user_id, workspace_id=workspace_id, project_id=project_id, client_request_id=uuid4()
            )
        )
    ).request
    runs = AgentRunsRepository(database)
    traced, untraced = uuid4(), uuid4()
    await runs.start(
        agent_run_id=traced, request_id=request.id, workspace_id=workspace_id,
        agent_id="planning", prompt_version="planning.v1.md", instruction="Draft two tasks",
    )
    await runs.start(
        agent_run_id=untraced, request_id=request.id, workspace_id=workspace_id,
        agent_id="progress", prompt_version="progress.v1.md",
    )
    stored = {run.id: run.extra for run in await runs.list_for_request(request.id)}
    assert stored == {traced: {"instruction": "Draft two tasks"}, untraced: {}}


@pytest.mark.asyncio
async def test_release_and_withdraw_only_move_actions_that_have_not_started(database):
    user_id, workspace_id, project_id = uuid4(), uuid4(), uuid4()
    request = (await RequestsRepository(database).admit(**admission_args(
        user_id=user_id, workspace_id=workspace_id, project_id=project_id, client_request_id=uuid4(),
    ))).request
    actions = ActionsRepository(database)
    now = datetime.now(UTC)

    async def create(title):
        return (await actions.create(
            request_id=request.id, user_id=user_id, workspace_id=workspace_id, project_id=project_id,
            tool_id="create_task", args={"title": title}, args_hash=title, summary=title, confirm_by="SELF",
            approver_user_id=user_id, required_role=None, expires_at=now,
        )).id

    kept, withdrawn, executing = await create("kept"), await create("withdrawn"), await create("executing")
    assert await actions.withdraw([withdrawn], reason="conflict", now=now) == 1
    released = await actions.release([kept, withdrawn, executing], {i: now + timedelta(minutes=15)
                                                                      for i in (kept, withdrawn, executing)})
    assert {row.id for row in released} == {kept, executing}
    assert await actions.claim_for_execution(executing, approved_by=user_id, args={}, args_hash="h", now=now)

    assert await actions.withdraw_open(request.id, reason="Request cancelled", now=now) == 1  # only `kept`
    stored = {i: await actions.get(i) for i in (kept, withdrawn, executing)}
    assert {i: row.status for i, row in stored.items()} == {
        kept: "WITHDRAWN", withdrawn: "WITHDRAWN", executing: "EXECUTING",
    }
    assert stored[withdrawn].error_message == "conflict"
    assert stored[kept].error_message == "Request cancelled"


@pytest.mark.asyncio
async def test_trace_steps_verdicts_and_retention(database):
    user_id, workspace_id, project_id = uuid4(), uuid4(), uuid4()
    requests = RequestsRepository(database)

    async def admit():
        return (await requests.admit(**admission_args(
            user_id=user_id, workspace_id=workspace_id, project_id=project_id, client_request_id=uuid4(),
        ))).request

    judged, unjudged = await admit(), await admit()
    trace = TraceRepository(database)

    async def record(request):
        plan = await trace.start(request_id=request.id, parent_id=None, kind="PLAN", name="planner", round=1,
                                 input={"remainingSteps": 6})
        call = await trace.start(request_id=request.id, parent_id=plan, kind="MODEL_CALL", name="planner")
        await trace.finish(call, status="SUCCEEDED", output={"content": "{}"}, error=None, model="deepseek/x")
        await trace.mark(call, status="REJECTED", error="missing finish")
        await trace.finish(plan, status="FAILED", output=None, error="AiError: invalid plan", model=None)
        return plan, call

    plan, call = await record(judged)
    await record(unjudged)
    steps = await trace.list_for_request(judged.id)
    assert [(s.kind, s.parent_id, s.status) for s in steps] == [
        ("PLAN", None, "FAILED"), ("MODEL_CALL", plan, "REJECTED"),
    ]
    assert steps[0].input == {"remainingSteps": 6} and steps[0].finished_at is not None
    assert (steps[1].model, steps[1].error) == ("deepseek/x", "missing finish")

    await UsageRecorder(UsageRepository(database)).record_model_call(
        ModelCallMeta(unjudged.id, user_id, workspace_id, project_id), model="deepseek/x", tokens=TokenUsage(),
        latency_ms=5, status="SUCCEEDED", trace_step_id=(await trace.list_for_request(unjudged.id))[1].id,
    )
    await trace.add_verdict(request_id=judged.id, step_id=plan, verdict="WRONG", reviewer="engineer-1",
                            error_type="PLAN_INVALID", note="Dispatched an agent outside the mode")
    await trace.add_verdict(request_id=judged.id, step_id=None, verdict="PARTIAL", reviewer="engineer-1")
    assert [v.verdict for v in await trace.list_verdicts(judged.id)] == ["WRONG", "PARTIAL"]
    with pytest.raises(ValueError):
        await trace.add_verdict(request_id=judged.id, step_id=None, verdict="MAYBE", reviewer="engineer-1")
    with pytest.raises(ValueError):  # a step of another request
        await trace.add_verdict(request_id=unjudged.id, step_id=call, verdict="CORRECT", reviewer="engineer-1")

    assert await trace.purge(started_before=datetime.now(UTC) - timedelta(days=1)) == 0
    # Both requests are past retention; only the one without verdicts loses its trace.
    assert await trace.purge(started_before=datetime.now(UTC) + timedelta(seconds=1)) == 2
    assert len(await trace.list_for_request(judged.id)) == 2
    assert await trace.list_for_request(unjudged.id) == []
    async with database() as session:
        usage = await session.scalar(select(UsageRecord).where(UsageRecord.request_id == unjudged.id))
    assert usage is not None and usage.trace_step_id is None  # usage is kept, its link cleared
