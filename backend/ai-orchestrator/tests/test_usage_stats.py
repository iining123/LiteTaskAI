"""P5: usage statistics against PostgreSQL (billing spec 3.4, 4.3) and their HTTP contract.

Data in the Sydney timezone (UTC+11 in November). The first request starts at 23:59:50 local and
its model calls finish after midnight; everything it used must count on the earlier day.
"""

import json
import os
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

import httpx
import pytest
import pytest_asyncio
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.main import create_app
from ai_orchestrator.persistence.models import (
    AiRequest,
    Base,
    Conversation,
    Message,
    RequestTransition,
    UsageRecord,
)
from ai_orchestrator.usage.stats import StatsQuery, UsageStats

FIXTURES = Path(__file__).resolve().parents[2] / "contracts" / "fixtures" / "usage_stats"
SYDNEY = ZoneInfo("Australia/Sydney")
MODEL = "deepseek/deepseek-flash"
LONG_QUESTION = "下周有哪些任务存在延期风险？请按负责人列出，并说明每个风险的原因、影响范围和建议的处理办法，越具体越好，谢谢。" * 2


@pytest_asyncio.fixture
async def database():
    url = os.environ.get("TEST_DATABASE_URL")
    if not url:
        pytest.skip("设置 TEST_DATABASE_URL 以运行真实 PostgreSQL 统计测试")
    schema = "test_stats_" + uuid4().hex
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


def utc(text_value: str) -> datetime:
    return datetime.fromisoformat(text_value).astimezone(UTC)


class World:
    """Two members of one workspace, plus requests that must be left out."""

    def __init__(self, sessions) -> None:
        self.sessions = sessions
        self.workspace, self.other_workspace = uuid4(), uuid4()
        self.me, self.colleague = uuid4(), uuid4()
        self.project, self.other_project = uuid4(), uuid4()
        self.requests: dict[str, UUID] = {}

    async def request(self, name, *, user, started, workspace=None, project=None, status="SUCCEEDED",
                      state="COMPLETED", reason="ANSWER_SAVED", mode="RISK_ANALYSIS", question=None,
                      calls=()) -> UUID:
        workspace = workspace or self.workspace
        project = project or self.project
        request_id = uuid4()
        async with self.sessions.begin() as session:
            conversation = Conversation(id=uuid4(), user_id=user, workspace_id=workspace, project_id=project, title="t")
            session.add(conversation)
            await session.flush()
            session.add(AiRequest(
                id=request_id, client_request_id=uuid4(), user_id=user, workspace_id=workspace, project_id=project,
                conversation_id=conversation.id, mode=mode, state=state, status=status, budget={},
                started_at=started, finished_at=started + timedelta(seconds=40) if status else None,
            ))
            await session.flush()
            if question:
                session.add(Message(id=uuid4(), conversation_id=conversation.id, request_id=request_id,
                                    workspace_id=workspace, role="USER", content=question))
            if reason:
                session.add(RequestTransition(request_id=request_id, from_state="RUNNING", to_state=state,
                                              reason=reason, actor="test"))
            for n, call in enumerate(calls):
                kind, agent, tool, (hit, miss, output), *metered = call
                session.add(UsageRecord(
                    request_id=request_id, user_id=user, workspace_id=workspace, project_id=project,
                    kind=kind, agent_id=agent, model=MODEL if kind == "MODEL" else None,
                    provider="deepseek" if kind == "MODEL" else None, tool_id=tool,
                    input_cache_hit_tokens=hit, input_cache_miss_tokens=miss, output_tokens=output,
                    reasoning_tokens=0, latency_ms=100, status="SUCCEEDED",
                    dimensions={"metered": False} if metered and metered[0] is False else {},
                    created_at=started + timedelta(seconds=40 + n),
                ))
        self.requests[name] = request_id
        return request_id


@pytest_asyncio.fixture
async def world(database):
    w = World(database)
    # 23:59:50 on the 14th in Sydney; its calls are written after midnight.
    await w.request("late", user=w.me, started=utc("2026-11-14T23:59:50+11:00"), question=LONG_QUESTION, calls=[
        ("MODEL", None, None, (0, 900, 30)),
        ("MODEL", "risk", None, (1200, 3100, 640)),
        ("TOOL", "risk", "list_tasks", (0, 0, 0)),
    ])
    await w.request("cancelled", user=w.me, started=utc("2026-11-15T12:00:00+11:00"), project=w.other_project,
                    status="CANCELLED", state="CANCELLED", reason="USER_CANCELLED", mode="CHAT", question="短问题",
                    calls=[
                        ("MODEL", "knowledge", None, (300, 1500, 210)),
                        ("TOOL", "knowledge", "ask_project_documents", (0, 0, 0), False),
                    ])
    await w.request("running", user=w.me, started=utc("2026-11-16T09:00:00+11:00"), status=None, state="RUNNING",
                    reason=None, mode=None)
    await w.request("colleague", user=w.colleague, started=utc("2026-11-15T13:00:00+11:00"), calls=[
        ("MODEL", "planning", None, (0, 2000, 500)),
    ])
    await w.request("other_workspace", user=w.me, started=utc("2026-11-15T10:00:00+11:00"),
                    workspace=w.other_workspace, calls=[("MODEL", "risk", None, (0, 7777, 7))])
    await w.request("after_end", user=w.me, started=utc("2026-11-17T00:00:30+11:00"),
                    calls=[("MODEL", "risk", None, (0, 9999, 9))])
    return w


def query(w: World, *, user: UUID | None, start="2026-11-14", end="2026-11-16", **kwargs) -> StatsQuery:
    return StatsQuery(workspace_id=w.workspace, user_id=user, start=date.fromisoformat(start),
                      end=date.fromisoformat(end), tz=SYDNEY, **kwargs)


async def direct_sum(sessions, request_ids) -> TokenUsage:
    async with sessions() as session:
        row = (await session.execute(select(
            func.sum(UsageRecord.input_cache_hit_tokens), func.sum(UsageRecord.input_cache_miss_tokens),
            func.sum(UsageRecord.output_tokens), func.sum(UsageRecord.reasoning_tokens),
        ).where(UsageRecord.request_id.in_(request_ids)))).one()
    return TokenUsage(input_cache_hit=row[0], input_cache_miss=row[1], output=row[2], reasoning=row[3])


async def test_summary_equals_the_direct_database_sum(world):
    w = world
    stats = UsageStats(w.sessions)
    mine = await stats.summary(query(w, user=w.me))
    assert mine.requests == 3
    assert (mine.model_calls, mine.tool_calls) == (3, 2)
    assert mine.tokens == await direct_sum(w.sessions, [w.requests["late"], w.requests["cancelled"]])

    team = await stats.summary(query(w, user=None))
    assert team.requests == 4
    assert team.tokens == await direct_sum(
        w.sessions, [w.requests["late"], w.requests["cancelled"], w.requests["colleague"]],
    )


async def test_a_request_that_crosses_midnight_counts_on_the_day_it_started(world):
    w = world
    series = await UsageStats(w.sessions).timeseries(query(w, user=w.me))
    by_day = {point.day.isoformat(): point for point in series.points}
    assert list(by_day) == ["2026-11-14", "2026-11-15", "2026-11-16"]  # every day, zero-filled
    assert by_day["2026-11-14"].requests == 1
    assert by_day["2026-11-14"].tokens == await direct_sum(w.sessions, [w.requests["late"]])
    assert by_day["2026-11-15"].tokens == await direct_sum(w.sessions, [w.requests["cancelled"]])
    assert by_day["2026-11-16"].requests == 1 and by_day["2026-11-16"].tokens.total == 0


async def test_the_same_data_splits_by_the_timezone_asked_for(world):
    w = world
    utc_day = StatsQuery(workspace_id=w.workspace, user_id=w.me, start=date(2026, 11, 15),
                         end=date(2026, 11, 15), tz=ZoneInfo("UTC"))
    # In UTC the "late" request started on the 14th at 12:59:50 and the cancelled one on the 15th 01:00.
    summary = await UsageStats(w.sessions).summary(utc_day)
    assert summary.requests == 2  # cancelled (15th 01:00 UTC) and running (15th 22:00 UTC)


async def test_breakdown_groups_by_agent_model_tool_and_project(world):
    w = world
    stats = UsageStats(w.sessions)
    agents = {item.key: item for item in (await stats.breakdown(query(w, user=w.me), "agent")).items}
    assert set(agents) == {"orchestrator", "risk", "knowledge"}
    assert agents["risk"].calls == 2 and agents["risk"].requests == 1
    assert agents["orchestrator"].tokens == TokenUsage(input_cache_miss=900, output=30)

    models = (await stats.breakdown(query(w, user=w.me), "model")).items
    assert [(m.key, m.calls) for m in models] == [(MODEL, 3)]
    tools = {item.key: item.calls for item in (await stats.breakdown(query(w, user=w.me), "tool")).items}
    assert tools == {"list_tasks": 1, "ask_project_documents": 1}
    projects = {item.key for item in (await stats.breakdown(query(w, user=w.me), "project")).items}
    assert projects == {str(w.project), str(w.other_project)}
    only_one_project = await stats.breakdown(query(w, user=w.me, project_id=w.project), "project")
    assert [item.key for item in only_one_project.items] == [str(w.project)]


async def test_platform_cost_is_never_returned(world):
    """estimatedCost is the platform's own cost; user-facing statistics always leave it null."""
    w = world
    stats = UsageStats(w.sessions)
    assert (await stats.summary(query(w, user=None))).estimated_cost is None
    assert all(p.estimated_cost is None for p in (await stats.timeseries(query(w, user=w.me))).points)
    assert all(i.estimated_cost is None for i in (await stats.breakdown(query(w, user=w.me), "model")).items)


async def test_request_list_shows_only_my_requests_newest_first(world):
    w = world
    view = await UsageStats(w.sessions).requests(query(w, user=w.me), page=1, size=20)
    assert view.total == 3
    assert [item.request_id for item in view.items] == [
        w.requests["running"], w.requests["cancelled"], w.requests["late"],
    ]
    running, cancelled, late = view.items
    assert (running.status, running.termination_reason, running.mode) == (None, None, "AUTO")
    assert (cancelled.status, cancelled.termination_reason, cancelled.metered) == (
        "CANCELLED", "USER_CANCELLED", False,
    )
    assert late.metered is True and late.termination_reason == "ANSWER_SAVED"
    assert late.message_preview == LONG_QUESTION[:80]
    assert late.tokens == await direct_sum(w.sessions, [w.requests["late"]])
    assert running.tokens.total == 0


async def test_request_list_pages(world):
    w = world
    stats = UsageStats(w.sessions)
    second = await stats.requests(query(w, user=w.me), page=2, size=2)
    assert (second.total, [item.request_id for item in second.items]) == (3, [w.requests["late"]])
    assert (await stats.requests(query(w, user=w.me), page=3, size=2)).items == []


# ---------- HTTP ----------


@pytest_asyncio.fixture
async def api(world):
    w = world
    app = create_app()
    admin = SimpleNamespace(require=AsyncMock())
    app.state.container = SimpleNamespace(
        identity=SimpleNamespace(authenticate=AsyncMock(return_value=UserContext(w.me, "me", "trace-stats"))),
        usage_stats=UsageStats(w.sessions),
        workspace_admin=admin,
    )
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://orchestrator") as client:
        yield SimpleNamespace(client=client, admin=admin, world=w)


def params(w: World, **extra) -> dict:
    return {"start": "2026-11-14", "end": "2026-11-16", "workspace_id": str(w.workspace),
            "tz": "Australia/Sydney", **extra}


def shape(value):
    if isinstance(value, dict):
        return {key: shape(item) for key, item in value.items()}
    if isinstance(value, list):
        return sorted({repr(shape(item)) for item in value})
    return type(value).__name__


def example(name: str) -> dict:
    return json.loads((FIXTURES / f"{name}.json").read_text(encoding="utf-8"))


# The examples hold a running request (nulls), a cancelled unmetered one and a finished one,
# like the seeded data, so every item shape in a real response appears in the example.
@pytest.mark.parametrize(("path", "extra", "name"), [
    ("summary", {}, "summary"),
    ("timeseries", {}, "timeseries"),
    ("breakdown", {"group_by": "agent"}, "breakdown"),
    ("requests", {}, "requests"),
])
async def test_responses_match_the_shared_examples(api, path, extra, name):
    response = await api.client.get(f"/api/v1/ai/usage/{path}", params=params(api.world, **extra))
    assert response.status_code == 200
    body = response.json()
    assert shape(body) == shape(example(name))


async def test_empty_range_matches_the_empty_example(api):
    response = await api.client.get(
        "/api/v1/ai/usage/requests", params=params(api.world, start="2026-10-01", end="2026-10-02"),
    )
    assert response.json() == example("requests_empty")


async def test_member_cannot_see_the_whole_workspace(api):
    api.admin.require.side_effect = AiError(ErrorCode.WORKSPACE_ADMIN_REQUIRED, "Workspace administrator access is required")
    response = await api.client.get("/api/v1/ai/usage/summary", params=params(api.world, scope="workspace"))
    assert response.status_code == 403
    assert response.json()["code"] == 40302


async def test_administrator_sees_the_whole_workspace(api):
    w = api.world
    response = await api.client.get("/api/v1/ai/usage/summary", params=params(w, scope="workspace"))
    assert response.status_code == 200 and response.json()["requests"] == 4
    api.admin.require.assert_awaited_once()
    assert api.admin.require.await_args.args[1] == w.workspace


async def test_request_list_ignores_scope_and_never_shows_others(api):
    w = api.world
    response = await api.client.get("/api/v1/ai/usage/requests", params=params(w, scope="workspace"))
    ids = {item["requestId"] for item in response.json()["items"]}
    assert str(w.requests["colleague"]) not in ids and len(ids) == 3
    api.admin.require.assert_not_awaited()


@pytest.mark.parametrize("bad", [
    {"tz": "Mars/Base"},
    {"start": "2026-11-16", "end": "2026-11-14"},
    {"start": "2025-01-01", "end": "2026-11-14"},
    {"scope": "everyone"},
])
async def test_invalid_parameters_are_rejected(api, bad):
    response = await api.client.get("/api/v1/ai/usage/summary", params=params(api.world, **bad))
    assert response.status_code == 400
    assert response.json()["code"] == 40001


async def test_workspace_and_timezone_are_required(api):
    response = await api.client.get("/api/v1/ai/usage/summary", params={"start": "2026-11-14", "end": "2026-11-16"})
    assert response.status_code == 400
