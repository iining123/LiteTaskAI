# ruff: noqa: F811
from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from sqlalchemy import update

from ai_orchestrator.core.errors import AiError
from ai_orchestrator.persistence.models import ActionProposalRow, AgentRun, AiRequest
from ai_orchestrator.persistence.repositories.conversations import ConversationsRepository
from ai_orchestrator.persistence.repositories.requests import RequestsRepository
from tests.test_admission_postgres import admission_args, database  # noqa: F401


async def admitted(sessions):
    args = admission_args(user_id=uuid4(), workspace_id=uuid4(), project_id=uuid4(), client_request_id=uuid4())
    request = (await RequestsRepository(sessions).admit(**args)).request
    return args, request


async def finish(sessions, request):
    async with sessions() as session, session.begin():
        await session.execute(update(AiRequest).where(AiRequest.id == request.id)
                              .values(state="COMPLETED", status="SUCCEEDED"))


async def add_action(sessions, request, status="PROPOSED"):
    action_id = uuid4()
    async with sessions() as session, session.begin():
        session.add(ActionProposalRow(id=action_id, request_id=request.id, user_id=request.user_id,
            workspace_id=request.workspace_id, project_id=request.project_id, tool_id="create_task",
            args={"title": "Reviewed title"}, args_hash="a" * 64, summary="Create task",
            status=status, confirm_by="SELF", expires_at=datetime.now(UTC) + timedelta(hours=1),
            result={"id": str(uuid4()), "title": "Reviewed title"} if status == "EXECUTED" else None))
    return action_id


async def test_history_restores_agent_citations_and_current_action_state(database):
    _, request = await admitted(database)
    await finish(database, request)
    action = await add_action(database, request, "EXECUTED")
    async with database() as session, session.begin():
        session.add(AgentRun(id=uuid4(), request_id=request.id, workspace_id=request.workspace_id,
            agent_id="knowledge", prompt_version="v1", status="SUCCEEDED", output={"found": True}))
        await session.execute(update(AiRequest).where(AiRequest.id == request.id)
            .values(result={"citations": [{"id": "source-1", "kind": "TASK", "refId": "task-1"}]}))
    snapshot = (await ConversationsRepository(database).execution_history({request.id}))[request.id]
    assert snapshot["agents"][0]["agentId"] == "knowledge"
    assert snapshot["citations"][0]["id"] == "source-1"
    assert snapshot["actions"][0]["status"] == "EXECUTED"
    assert snapshot["actions"][0]["actionId"] == str(action)
    assert snapshot["actions"][0]["result"]["title"] == "Reviewed title"


async def test_deleted_chat_is_hidden_cannot_resume_and_revokes_only_pending_cards(database):
    args, request = await admitted(database)
    await finish(database, request)
    pending = await add_action(database, request)
    executed = await add_action(database, request, "EXECUTED")
    repo = ConversationsRepository(database)
    await repo.hide(request.conversation_id, args["user_id"], args["workspace_id"])
    assert await repo.get(request.conversation_id) is None
    assert await repo.list_for_user(args["user_id"], args["project_id"]) == []
    async with database() as session:
        assert (await session.get(ActionProposalRow, pending)).status == "WITHDRAWN"
        assert (await session.get(ActionProposalRow, executed)).status == "EXECUTED"
        assert await session.get(AiRequest, request.id) is not None
    args.update(conversation_id=request.conversation_id, client_request_id=uuid4())
    with pytest.raises(AiError):
        await RequestsRepository(database).admit(**args)


async def test_delete_rejects_other_owner_or_running_request(database):
    args, request = await admitted(database)
    repo = ConversationsRepository(database)
    with pytest.raises(AiError):
        await repo.hide(request.conversation_id, uuid4(), args["workspace_id"])
    with pytest.raises(AiError):
        await repo.hide(request.conversation_id, args["user_id"], args["workspace_id"])
    assert await repo.get(request.conversation_id) is not None
