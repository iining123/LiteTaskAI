"""P5: the usage event sent to billing, the outbox relay, and Tool usage (billing spec 3.2, 10).

Contract tests compare the events with backend/contracts/fixtures/usage_recorded/, which billing
(P3) uses as input. Tests marked with the database fixture need TEST_DATABASE_URL.
"""

import asyncio
import json
import os
import re
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import UUID, uuid4

import pytest
import pytest_asyncio
from pydantic import ConfigDict
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.contracts.usage_recorded import ROUTING_KEY, UsageRecorded, UsageStep
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.messaging import outbox as outbox_module
from ai_orchestrator.messaging import rabbitmq as rabbitmq_module
from ai_orchestrator.messaging.outbox import OutboxRelay, backoff_seconds
from ai_orchestrator.messaging.rabbitmq import RabbitPublisher
from ai_orchestrator.persistence.models import AiRequest, Base, Conversation, IntegrationEvent, OutboxEvent
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.outbound_auth.forward_user_headers import ForwardUserHeaders
from ai_orchestrator.tools.runtime import ToolRuntime, tool_usage
from ai_orchestrator.tracing.integration_events import IntegrationEvents
from ai_orchestrator.usage.reporter import UsageReporter, build_usage_event, request_mode
from tests.usage_scenarios import CAPABILITY, FIXTURES, Scenario, scenarios

# Billing spec 3.2: every terminal reason and the statuses it may carry.
TERMINATION_REASONS = {
    "ANSWER_SAVED": {"SUCCEEDED", "PARTIAL"},
    "USER_CANCELLED": {"CANCELLED"},
    "REQUEST_FAILED": {"FAILED"},
    "STALE_REQUEST": {"FAILED"},
    "ADMISSION_FAILED": {"FAILED"},
}
ORCHESTRATOR_SOURCE = Path(__file__).resolve().parents[1] / "src/ai_orchestrator/orchestration/orchestrator.py"


class StrictStep(UsageStep):
    model_config = ConfigDict(extra="forbid")


class StrictEvent(UsageRecorded):
    """What a strict receiver accepts: no unknown fields, every type right (billing spec 12)."""

    model_config = ConfigDict(extra="forbid")
    steps: list[StrictStep]  # type: ignore[assignment]


def example(name: str) -> dict:
    return json.loads((FIXTURES / "usage_recorded" / f"{name}.json").read_text(encoding="utf-8"))


def event_json(scenario: Scenario) -> dict:
    event = build_usage_event(
        scenario.request, scenario.records, capability=CAPABILITY, termination_reason=scenario.termination_reason,
    )
    return event.model_dump(mode="json", by_alias=True)


# ---------- contract: the event equals the shared example ----------


@pytest.mark.parametrize("name", list(scenarios()))
def test_event_matches_the_shared_example(name):
    assert event_json(scenarios()[name]) == example(name)


@pytest.mark.parametrize("name", list(scenarios()))
def test_shared_example_passes_a_strict_receiver(name):
    data = example(name)
    event = StrictEvent.model_validate(data)
    assert event.status in TERMINATION_REASONS[event.termination_reason]
    assert event.totals == sum((step.tokens for step in event.steps), TokenUsage())
    assert set(data) == {
        "schemaVersion", "requestId", "workspaceId", "userId", "reservationId", "capability", "origin", "mode",
        "status", "terminationReason", "startedAt", "finishedAt", "totals", "steps",
    }
    assert set(data["totals"]) == {"inputCacheHit", "inputCacheMiss", "output", "reasoning"}


def test_examples_cover_every_terminal_reason_and_a_missing_reservation():
    examples = [example(name) for name in scenarios()]
    assert {e["terminationReason"] for e in examples} == set(TERMINATION_REASONS)
    assert {e["status"] for e in examples} == {"SUCCEEDED", "PARTIAL", "CANCELLED", "FAILED"}
    assert any(e["reservationId"] is None for e in examples)
    assert any(not step["metered"] for e in examples for step in e["steps"])


def test_every_terminal_reason_in_the_orchestrator_is_in_the_contract():
    """A new terminal reason must be added to billing spec 3.2 (and here) before it is used."""
    used = set(re.findall(r'reason="([A-Z_]+)"', ORCHESTRATOR_SOURCE.read_text(encoding="utf-8")))
    assert used == set(TERMINATION_REASONS)


def test_unmetered_tool_step_is_flagged_and_its_marker_left_out_of_dimensions():
    steps = event_json(scenarios()["succeeded"])["steps"]
    ask = next(step for step in steps if step["toolId"] == "ask_project_documents")
    tasks = next(step for step in steps if step["toolId"] == "list_tasks")
    assert ask["metered"] is False and ask["dimensions"] == {}
    assert tasks["metered"] is True


def test_mode_is_direct_for_a_chosen_agent_and_auto_before_classification():
    request = scenarios()["failed"].request
    assert request_mode(request) == "DIRECT"
    request.requested_agent_id = None
    assert request_mode(request) == "AUTO"
    request.mode = "RISK_ANALYSIS"
    assert request_mode(request) == "RISK_ANALYSIS"


# ---------- Tool usage ----------


@pytest.mark.parametrize(("body", "expected"), [
    ({"usage": {"inputCacheMiss": 10, "output": 3}}, TokenUsage(input_cache_miss=10, output=3)),
    ({"code": 0, "data": {"answer": "x", "usage": {"inputCacheHit": 5}}}, TokenUsage(input_cache_hit=5)),
    ({"data": {"answer": "x"}}, None),
    ({"usage": {"output": "lots"}}, None),
    ([1, 2], None),
    (None, None),
])
def test_tool_usage_reads_an_optional_usage_field(body, expected):
    assert tool_usage(body) == expected


@pytest.fixture
def tool_harness():
    load_plugins()
    config = load_config(Path(__file__).resolve().parents[1] / "config")
    usage = SimpleNamespace(record_tool_call=AsyncMock())
    connector = SimpleNamespace(invoke=AsyncMock(return_value={"code": 0, "data": {"answer": "A", "sources": []}}))
    runtime = ToolRuntime(
        config, {"http": connector}, {"forward_user_headers": ForwardUserHeaders()},
        SimpleNamespace(), SimpleNamespace(publish=AsyncMock()), usage,
    )
    context = ToolCallContext(
        request_id=uuid4(), user=UserContext(uuid4(), "Student", "trace-tool"),
        workspace_id=uuid4(), project_id=uuid4(), agent_id="knowledge", agent_run_id=uuid4(),
    )
    return SimpleNamespace(runtime=runtime, usage=usage, connector=connector, context=context, config=config)


async def test_document_retrieval_is_metered_like_other_tools(tool_harness):
    # ask_project_documents now calls /retrieve, which runs no chat model inside ai-service, so
    # there is no hidden model usage and the step is metered like any other tool.
    h = tool_harness
    await h.runtime.call(h.context, "ask_project_documents", {"question": "Login requirements?"})
    kwargs = h.usage.record_tool_call.await_args.kwargs
    assert kwargs["metered"] is True and kwargs["tokens"] is None


async def test_tools_flagged_unmetered_record_unmetered_steps(tool_harness):
    # A tool whose model usage we cannot see (unmetered_usage: true) is reported as unmetered
    # unless its response carries a usage field.
    h = tool_harness
    tool = h.config.tools["ask_project_documents"]
    h.config.tools["ask_project_documents"] = tool.model_copy(update={"unmetered_usage": True})
    await h.runtime.call(h.context, "ask_project_documents", {"question": "Login requirements?"})
    kwargs = h.usage.record_tool_call.await_args.kwargs
    assert kwargs["metered"] is False and kwargs["tokens"] is None


async def test_reported_tool_usage_is_recorded_and_metered(tool_harness):
    h = tool_harness
    h.connector.invoke.return_value = {"code": 0, "data": {"answer": "A", "sources": [], "usage": {"output": 42}}}
    await h.runtime.call(h.context, "ask_project_documents", {"question": "Login requirements?"})
    kwargs = h.usage.record_tool_call.await_args.kwargs
    assert kwargs["metered"] is True and kwargs["tokens"] == TokenUsage(output=42)


async def test_ordinary_tools_stay_metered(tool_harness):
    h = tool_harness
    h.connector.invoke.return_value = {"code": 0, "data": []}
    await h.runtime.call(h.context, "list_documents", {})
    assert h.usage.record_tool_call.await_args.kwargs["metered"] is True


# ---------- reporter and relay against PostgreSQL ----------


@pytest_asyncio.fixture
async def database():
    url = os.environ.get("TEST_DATABASE_URL")
    if not url:
        pytest.skip("设置 TEST_DATABASE_URL 以运行真实 PostgreSQL 用量上报测试")
    schema = "test_usage_" + uuid4().hex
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


async def seed(sessions, scenario: Scenario, *, request_id: UUID | None = None) -> UUID:
    request = scenario.request
    async with sessions.begin() as session:
        if await session.get(Conversation, request.conversation_id) is None:
            session.add(Conversation(id=request.conversation_id, user_id=request.user_id,
                                     workspace_id=request.workspace_id, project_id=request.project_id, title="t"))
            await session.flush()
        row = AiRequest(**{c.key: getattr(request, c.key) for c in AiRequest.__table__.columns})
        if request_id is not None:
            row.id, row.client_request_id = request_id, uuid4()
        session.add(row)
        await session.flush()
        for record in scenario.records:
            copy = type(record)(**{c.key: getattr(record, c.key) for c in type(record).__table__.columns})
            copy.request_id = row.id
            if request_id is not None:
                copy.id = uuid4()
            session.add(copy)
    return row.id


async def stored_events(sessions, point: str) -> list[IntegrationEvent]:
    async with sessions() as session:
        return list(await session.scalars(select(IntegrationEvent).where(IntegrationEvent.point == point)
                                          .order_by(IntegrationEvent.id)))


@pytest.mark.parametrize("name", list(scenarios()))
async def test_reporter_writes_the_example_event_to_the_outbox(database, name):
    scenario = scenarios()[name]
    await seed(database, scenario)
    events = IntegrationEvents(database)
    reporter = UsageReporter(database, CAPABILITY, events, mq_enabled=True)

    assert await reporter.report(scenario.request.id, scenario.termination_reason, trace_id="trace-1") is True
    await events.drain()

    async with database() as session:
        row = (await session.scalars(select(OutboxEvent))).one()
    assert (row.event_type, row.message_id, row.trace_id) == (ROUTING_KEY, str(scenario.request.id), "trace-1")
    assert row.payload == example(name)
    [written] = await stored_events(database, "orch.usage.outbox_written")
    assert written.outcome == "OK" and written.request_id == scenario.request.id
    assert written.detail == {
        "status": row.payload["status"], "terminationReason": scenario.termination_reason,
        "totalTokens": sum(row.payload["totals"].values()), "stepCount": len(row.payload["steps"]),
        "unmeteredSteps": sum(not step["metered"] for step in row.payload["steps"]),
    }


async def test_reporting_twice_keeps_one_event(database):
    scenario = scenarios()["cancelled"]
    await seed(database, scenario)
    reporter = UsageReporter(database, CAPABILITY, IntegrationEvents(database), mq_enabled=True)
    assert await reporter.report(scenario.request.id, "USER_CANCELLED")
    assert await reporter.report(scenario.request.id, "USER_CANCELLED")
    async with database() as session:
        assert await session.scalar(select(func.count()).select_from(OutboxEvent)) == 1


async def test_a_failed_write_is_recorded_and_raised(database):
    events = IntegrationEvents(database)
    reporter = UsageReporter(database, CAPABILITY, events, mq_enabled=True)
    missing = uuid4()
    with pytest.raises(LookupError):
        await reporter.report(missing, "REQUEST_FAILED", trace_id="trace-2")
    await events.drain()
    [written] = await stored_events(database, "orch.usage.outbox_written")
    assert (written.outcome, written.request_id, written.trace_id) == ("ERROR", missing, "trace-2")


class FakeBroker:
    """Publisher whose availability the test switches; records what was confirmed."""

    def __init__(self) -> None:
        self.up = True
        self.started = True
        self.sent: list[tuple[str, str, dict, str | None]] = []
        self.delay = 0.0

    async def start(self) -> None:
        if not self.up:
            raise ConnectionError("broker down")
        self.started = True

    async def publish(self, routing_key, message_id, payload, *, trace_id=None):
        await asyncio.sleep(self.delay)
        if not self.up:
            raise ConnectionError("broker down")
        self.sent.append((routing_key, message_id, payload, trace_id))


async def outbox_rows(sessions) -> list[OutboxEvent]:
    async with sessions() as session:
        return list(await session.scalars(select(OutboxEvent).order_by(OutboxEvent.id)))


async def report_requests(sessions, events, count: int) -> list[UUID]:
    reporter = UsageReporter(sessions, CAPABILITY, events, mq_enabled=True)
    ids = []
    for _ in range(count):
        request_id = await seed(sessions, scenarios()["succeeded"], request_id=uuid4())
        assert await reporter.report(request_id, "ANSWER_SAVED", trace_id=f"trace-{request_id}")
        ids.append(request_id)
    return ids


async def test_events_written_while_the_broker_is_down_are_all_sent_once_it_returns(database):
    events = IntegrationEvents(database)
    broker = FakeBroker()
    relay = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    broker.up = False
    ids = await report_requests(database, events, 10)

    assert await relay.publish_batch() == 0
    rows = await outbox_rows(database)
    assert all(row.published_at is None for row in rows)
    # Backoff belongs to the relay (v1.1): the row gets no timer of its own.
    assert rows[0].attempts == 1 and rows[0].next_attempt_at is None
    assert relay.broker_failures == 1
    # The oldest event stays first in line and is the next probe.
    assert await relay.publish_batch() == 0
    assert [row.attempts for row in await outbox_rows(database)][:3] == [2, 0, 0]
    assert relay.broker_failures == 2

    # As soon as the broker is back, everything waiting goes out in the next batch.
    broker.up = True
    assert await relay.publish_batch() == 10
    assert relay.broker_failures == 0
    assert sorted(message_id for _, message_id, _, _ in broker.sent) == sorted(str(i) for i in ids)
    assert all(trace == f"trace-{message_id}" for _, message_id, _, trace in broker.sent)
    rows = await outbox_rows(database)
    assert all(row.published_at is not None and row.delivered_via == "MQ" for row in rows)
    assert await relay.publish_batch() == 0

    await events.drain()
    published = await stored_events(database, "orch.usage.published")
    assert [e.outcome for e in published].count("RETRY") == 2
    assert [e.outcome for e in published].count("OK") == 10
    assert published[0].detail == {"attempt": 1, "error": "ConnectionError"}


async def test_two_relays_running_together_send_each_event_once(database):
    events = IntegrationEvents(database)
    broker = FakeBroker()
    broker.delay = 0.01
    ids = await report_requests(database, events, 10)
    first = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    second = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    first.BATCH_SIZE = second.BATCH_SIZE = 3
    while sum(await asyncio.gather(first.publish_batch(), second.publish_batch())) > 0:
        pass
    assert sorted(message_id for _, message_id, _, _ in broker.sent) == sorted(str(i) for i in ids)


async def test_relay_keeps_trying_to_connect_and_then_sends(database, monkeypatch):
    events = IntegrationEvents(database)
    broker = FakeBroker()
    broker.started, broker.up = False, False
    await report_requests(database, events, 1)
    relay = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    attempts = 0
    real_sleep = asyncio.sleep

    async def fast_sleep(_seconds):
        nonlocal attempts
        attempts += 1
        if attempts == 3:
            broker.up = True
        await real_sleep(0)

    monkeypatch.setattr(outbox_module.asyncio, "sleep", fast_sleep)
    task = asyncio.create_task(relay.run_forever())
    for _ in range(200):
        if broker.sent:
            break
        await real_sleep(0.01)
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)
    assert len(broker.sent) == 1 and attempts >= 3


def test_backoff_doubles_and_is_capped_at_thirty_seconds():
    assert [backoff_seconds(n) for n in (1, 2, 3, 4, 5, 6)] == [1, 2, 4, 8, 16, 30]
    assert backoff_seconds(100) == 30


async def test_disabled_reporting_writes_nothing():
    sessions = Mock(side_effect=AssertionError("no database access when MQ is off"))
    reporter = UsageReporter(sessions, CAPABILITY, Mock())
    assert await reporter.report(uuid4(), "ANSWER_SAVED") is False



async def test_publisher_refuses_to_drop_unroutable_events(monkeypatch):
    """Billing may start after the orchestrator: an event with no bound queue must be returned
    and raise (so it stays in the outbox), not be silently dropped by RabbitMQ (billing spec 3.2)."""
    exchange = SimpleNamespace(publish=AsyncMock())
    channel = SimpleNamespace(declare_exchange=AsyncMock(return_value=exchange))
    connection = SimpleNamespace(channel=AsyncMock(return_value=channel), close=AsyncMock())
    monkeypatch.setattr(rabbitmq_module.aio_pika, "connect_robust", AsyncMock(return_value=connection))
    publisher = RabbitPublisher("amqp://test")
    await publisher.start()
    await publisher.publish(ROUTING_KEY, "m-1", {"requestId": "m-1"}, trace_id="trace-9")

    assert connection.channel.await_args.kwargs == {"publisher_confirms": True, "on_return_raises": True}
    message = exchange.publish.await_args.args[0]
    assert exchange.publish.await_args.kwargs == {"routing_key": ROUTING_KEY, "mandatory": True}
    assert (message.message_id, message.content_type, message.headers) == (
        "m-1", "application/json", {"x-trace-id": "trace-9"},
    )
