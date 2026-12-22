"""真实 PostgreSQL 并发测试；TEST_DATABASE_URL 指向专用测试库。

每次只创建/清理随机 schema，不清空业务表。无测试库时明确 skip。
"""
import asyncio
import os
from datetime import timedelta
from uuid import uuid4

import pytest
import pytest_asyncio
from sqlalchemy import select, text, update
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from ai_orchestrator.orchestration.state_machine import RequestState
from ai_orchestrator.persistence.models import AiRequest, Base, Conversation, RequestTransition
from ai_orchestrator.persistence.repositories.requests import RequestsRepository


@pytest_asyncio.fixture
async def database():
    url = os.environ.get("TEST_DATABASE_URL")
    if not url:
        pytest.skip("设置 TEST_DATABASE_URL 以运行真实 PostgreSQL 并发验收")
    schema = "test_claim_" + uuid4().hex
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


async def seed(sessions, state="ADMITTED"):
    user_id, workspace_id, project_id, conversation_id, request_id = [uuid4() for _ in range(5)]
    async with sessions.begin() as session:
        session.add(Conversation(id=conversation_id, user_id=user_id, workspace_id=workspace_id,
                                 project_id=project_id, title="claim test"))
        await session.flush()
        session.add(AiRequest(id=request_id, client_request_id=uuid4(), user_id=user_id,
                              workspace_id=workspace_id, project_id=project_id,
                              conversation_id=conversation_id, state=state, budget={}))
    return request_id


@pytest.mark.asyncio
async def test_independent_repositories_compete_and_terminal_request_never_restarts(database):
    request_id = await seed(database)
    # Independent sessions simulate separate service instances.
    results = await asyncio.gather(*(RequestsRepository(database).claim_for_run(request_id) for _ in range(8)))
    assert results.count(True) == 1
    assert results.count(False) == 7
    async with database() as session:
        row = await session.get(AiRequest, request_id)
        assert row.state == "RUNNING"
    async with database.begin() as session:
        await session.execute(update(AiRequest).where(AiRequest.id == request_id).values(state="COMPLETED"))
    assert await RequestsRepository(database).claim_for_run(request_id) is False


@pytest.mark.asyncio
@pytest.mark.parametrize("state", ["RUNNING", "SYNTHESIZING", "COMPLETED", "FAILED", "CANCELLED"])
async def test_only_admitted_can_be_claimed(database, state):
    request_id = await seed(database, state)
    repo = RequestsRepository(database)
    assert await repo.claim_for_run(request_id) is False
    assert await repo.claim_for_run(uuid4()) is False


async def transitions_of(sessions, request_id):
    async with sessions() as session:
        rows = await session.scalars(
            select(RequestTransition).where(RequestTransition.request_id == request_id).order_by(RequestTransition.id)
        )
        return [(row.from_state, row.to_state, row.reason, row.actor) for row in rows]


@pytest.mark.asyncio
async def test_concurrent_terminal_moves_have_one_winner_and_one_log_row(database):
    request_id = await seed(database, "RUNNING")
    repos = [RequestsRepository(database, instance_id=f"instance-{i}") for i in range(6)]
    targets = [RequestState.CANCELLED, RequestState.FAILED] * 3
    moved = await asyncio.gather(*(
        repo.transition(request_id, target, reason="race") for repo, target in zip(repos, targets, strict=True)
    ))
    winners = [m for m in moved if m is not None]
    assert len(winners) == 1 and winners[0].from_state == RequestState.RUNNING
    log = await transitions_of(database, request_id)
    assert len(log) == 1 and log[0][:3] == ("RUNNING", winners[0].to_state.value, "race")
    async with database() as session:
        assert (await session.get(AiRequest, request_id)).state == winners[0].to_state.value


@pytest.mark.asyncio
async def test_transition_sets_fields_and_returns_side_effect_data(database):
    request_id = await seed(database, "SYNTHESIZING")
    repo = RequestsRepository(database, instance_id="worker-a")
    moved = await repo.transition(request_id, RequestState.COMPLETED, reason="done", status="SUCCEEDED",
                                  result={"answer": "ok"})
    assert moved is not None and moved.to_state == RequestState.COMPLETED
    async with database() as session:
        row = await session.get(AiRequest, request_id)
        assert (row.state, row.status, row.result) == ("COMPLETED", "SUCCEEDED", {"answer": "ok"})
        assert moved.user_id == row.user_id
    assert await repo.transition(request_id, RequestState.FAILED, reason="late") is None
    assert await transitions_of(database, request_id) == [("SYNTHESIZING", "COMPLETED", "done", "worker-a")]


@pytest.mark.asyncio
async def test_claim_takes_the_lease_and_only_the_owner_renews_it(database):
    request_id = await seed(database)
    owner, other = RequestsRepository(database, "owner"), RequestsRepository(database, "other")
    assert await owner.claim_for_run(request_id)
    assert await owner.heartbeat(request_id)
    assert not await other.heartbeat(request_id)
    await other.transition(request_id, RequestState.CANCELLED, reason="user")
    assert not await owner.heartbeat(request_id)


@pytest.mark.asyncio
async def test_list_stale_finds_silent_owners_and_unclaimed_requests(database):
    fresh = await seed(database)
    silent = await seed(database)
    repo = RequestsRepository(database, "owner")
    assert await repo.claim_for_run(silent)
    assert await repo.list_stale(stale_after=timedelta(minutes=5)) == []
    async with database.begin() as session:
        await session.execute(
            update(AiRequest).where(AiRequest.id == silent).values(heartbeat_at=text("now() - interval '10 minutes'"))
        )
        await session.execute(
            update(AiRequest).where(AiRequest.id == fresh).values(started_at=text("now() - interval '10 minutes'"))
        )
    stale = await repo.list_stale(stale_after=timedelta(minutes=5))
    assert {row.id for row in stale} == {silent, fresh}
