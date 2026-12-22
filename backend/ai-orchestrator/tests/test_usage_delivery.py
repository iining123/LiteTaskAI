"""Billing v1.1 (P5): two delivery paths, relay-level backoff, and the lookup for billing's review.

Tests that take the database fixture need TEST_DATABASE_URL (see test_usage_reporting.py).
"""

import asyncio
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from uuid import uuid4

import httpx
import pytest
from fastapi import FastAPI
from sqlalchemy import select, update

from ai_orchestrator.api import internal_usage
from ai_orchestrator.api.errors import install_error_handlers
from ai_orchestrator.contracts.usage_recorded import ROUTING_KEY
from ai_orchestrator.core.config_models import ServiceConfig
from ai_orchestrator.messaging import outbox as outbox_module
from ai_orchestrator.messaging.outbox import BACKOFF_CAP_SECONDS, OutboxRelay, outbox_backlog
from ai_orchestrator.persistence.models import AiRequest, OutboxEvent, RequestTransition
from ai_orchestrator.tracing.integration_events import IntegrationEvents
from ai_orchestrator.usage.direct import DirectUsageSender
from ai_orchestrator.usage.reporter import UsageReporter
from tests.test_usage_reporting import (  # noqa: F401
    FakeBroker,
    database,
    example,
    outbox_rows,
    report_requests,
    seed,
    stored_events,
)
from tests.usage_scenarios import CAPABILITY, scenarios

BILLING = ServiceConfig(name="billing-service", base_url="http://billing:8085", timeout_ms=1500)


# ---------- relay: backoff per broker, not per row ----------


async def test_relay_waits_at_most_thirty_seconds_and_sends_everything_on_recovery(
    database, monkeypatch,  # noqa: F811
):
    events = IntegrationEvents(database)
    broker = FakeBroker()
    ids = await report_requests(database, events, 5)
    broker.up = False
    relay = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    delays: list[float] = []
    real_sleep = asyncio.sleep

    async def fast_sleep(seconds):
        if seconds:  # FakeBroker's own sleep(0) goes through the same patched asyncio
            delays.append(seconds)
        if len(delays) == 12:  # the broker comes back after a long outage
            broker.up = True
        await real_sleep(0)

    monkeypatch.setattr(outbox_module.asyncio, "sleep", fast_sleep)
    task = asyncio.create_task(relay.run_forever())
    # Stop only once the relay is back to polling: after the last send it still has to
    # mark the rows delivered, which can take longer than one check on a slow runner.
    for _ in range(500):
        if len(broker.sent) == len(ids) and len(delays) > 12:
            break
        await real_sleep(0.01)
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)

    assert sorted(message_id for _, message_id, _, _ in broker.sent) == sorted(str(i) for i in ids)
    outage = delays[:12]
    assert max(outage) <= BACKOFF_CAP_SECONDS * 1.2
    assert outage[-1] >= BACKOFF_CAP_SECONDS * 0.8  # reached the cap
    # After recovery the relay is back to its normal poll: no row waits out a timer of its own.
    assert delays[12:] and all(delay == relay.POLL_INTERVAL_SECONDS for delay in delays[12:])


async def test_a_full_batch_is_followed_at_once_by_the_next(database, monkeypatch):  # noqa: F811
    events = IntegrationEvents(database)
    broker = FakeBroker()
    await report_requests(database, events, 7)
    relay = OutboxRelay(database, broker, events)  # type: ignore[arg-type]
    relay.BATCH_SIZE = 3
    delays: list[float] = []
    real_sleep = asyncio.sleep

    async def fast_sleep(seconds):
        if seconds:  # FakeBroker's own sleep(0) goes through the same patched asyncio
            delays.append(seconds)
        await real_sleep(0)

    monkeypatch.setattr(outbox_module.asyncio, "sleep", fast_sleep)
    task = asyncio.create_task(relay.run_forever())
    # Wait for the pause after the last batch too, not just the last send (see above).
    for _ in range(200):
        if len(broker.sent) == 7 and delays:
            break
        await real_sleep(0.01)
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)
    # Batches of 3, 3 and 1: only the short last batch is followed by the normal poll pause.
    assert len(broker.sent) == 7 and delays[:1] == [relay.POLL_INTERVAL_SECONDS]


def test_jitter_stays_within_twenty_percent():
    relay = OutboxRelay(None, None, None)  # type: ignore[arg-type]
    relay.broker_failures = 50
    samples = [relay.next_delay() for _ in range(200)]
    assert all(24 <= delay <= 36 for delay in samples) and len(set(samples)) > 1
    relay.broker_failures = 0
    assert relay.next_delay() == relay.POLL_INTERVAL_SECONDS


async def test_backlog_reports_count_and_oldest_age(database):  # noqa: F811
    assert await outbox_backlog(database) == {"pending": 0, "oldestPendingSeconds": None}
    await report_requests(database, IntegrationEvents(database), 2)
    async with database.begin() as session:
        await session.execute(update(OutboxEvent).values(created_at=datetime.now(UTC) - timedelta(minutes=6)))
    backlog = await outbox_backlog(database)
    assert backlog["pending"] == 2 and 355 <= backlog["oldestPendingSeconds"] <= 370


# ---------- path 1: direct HTTP ----------


def billing_answering(handler) -> DirectUsageSender:
    return DirectUsageSender(httpx.AsyncClient(transport=httpx.MockTransport(handler)), BILLING)


@pytest.mark.parametrize(
    ("answer", "outcome", "error"),
    [
        (httpx.Response(200, json={"ledgerEntryId": "x"}), "OK", None),
        (httpx.Response(400, json={"code": 40001}), "REJECTED", "billing returned 400"),
        (httpx.Response(503, json={"code": 50301}), "ERROR", "HTTP 503"),
        (httpx.ConnectError("refused"), "ERROR", "ConnectError"),
        (httpx.ReadTimeout("slow"), "ERROR", "ReadTimeout"),
    ],
)
async def test_direct_sender_outcomes(answer, outcome, error):
    seen = []

    def handler(request):
        seen.append(request)
        if isinstance(answer, Exception):
            raise answer
        return answer

    result, detail = await billing_answering(handler).send({"requestId": "r-1"}, "trace-1")
    assert (result, detail["error"]) == (outcome, error)
    assert str(seen[0].url) == "http://billing:8085/internal/v1/usage"
    assert seen[0].headers["X-Trace-Id"] == "trace-1"
    assert seen[0].headers["X-Request-Source"] == "ai-orchestrator"


class FakeDirect:
    def __init__(self, outcome="OK"):
        self.outcome = outcome
        self.sent: list[dict] = []

    async def send(self, payload, trace_id):
        self.sent.append(payload)
        return self.outcome, {"httpStatus": 200 if self.outcome == "OK" else None, "error": None, "latencyMs": 3}


async def test_direct_success_marks_the_event_delivered_and_the_relay_skips_it(database):  # noqa: F811
    scenario = scenarios()["succeeded"]
    await seed(database, scenario)
    events = IntegrationEvents(database)
    direct = FakeDirect("OK")
    reporter = UsageReporter(database, CAPABILITY, events, mq_enabled=True, direct=direct)  # type: ignore[arg-type]

    assert await reporter.report(scenario.request.id, "ANSWER_SAVED", trace_id="trace-1")
    assert direct.sent == [example("succeeded")]
    [row] = await outbox_rows(database)
    assert row.published_at is not None and row.delivered_via == "HTTP"
    broker = FakeBroker()
    assert await OutboxRelay(database, broker, events).publish_batch() == 0  # type: ignore[arg-type]
    assert broker.sent == []
    # A repeated terminal report neither writes nor sends again.
    assert await reporter.report(scenario.request.id, "ANSWER_SAVED")
    assert len(direct.sent) == 1

    await events.drain()
    [recorded] = await stored_events(database, "orch.usage.direct")
    assert (recorded.outcome, recorded.trace_id, recorded.latency_ms) == ("OK", "trace-1", 3)
    assert recorded.request_id == scenario.request.id


@pytest.mark.parametrize("outcome", ["ERROR", "REJECTED"])
async def test_direct_failure_leaves_the_event_to_the_relay(database, outcome):  # noqa: F811
    scenario = scenarios()["cancelled"]
    await seed(database, scenario)
    events = IntegrationEvents(database)
    reporter = UsageReporter(
        database, CAPABILITY, events, mq_enabled=True, direct=FakeDirect(outcome),  # type: ignore[arg-type]
    )
    assert await reporter.report(scenario.request.id, "USER_CANCELLED")
    [row] = await outbox_rows(database)
    assert row.published_at is None
    broker = FakeBroker()
    assert await OutboxRelay(database, broker, events).publish_batch() == 1  # type: ignore[arg-type]
    assert broker.sent[0][2] == example("cancelled")
    assert (await outbox_rows(database))[0].delivered_via == "MQ"


async def test_direct_success_while_the_relay_holds_the_row_leaves_it_to_the_relay(database):  # noqa: F811
    scenario = scenarios()["succeeded"]
    await seed(database, scenario)
    reporter = UsageReporter(database, CAPABILITY, IntegrationEvents(database), mq_enabled=True)
    assert await reporter.report(scenario.request.id, "ANSWER_SAVED")
    [row] = await outbox_rows(database)
    reporter._direct = FakeDirect("OK")  # type: ignore[assignment]
    async with database() as relay_session, relay_session.begin():
        await relay_session.execute(select(OutboxEvent).where(OutboxEvent.id == row.id).with_for_update())
        # Must not block on the relay's lock; billing deduplicates the relay's copy.
        await asyncio.wait_for(reporter._deliver_direct(row, None), 2)
    assert (await outbox_rows(database))[0].published_at is None


async def test_direct_path_is_off_when_reporting_is_off():
    direct = FakeDirect()
    reporter = UsageReporter(None, CAPABILITY, IntegrationEvents(None), direct=direct)  # type: ignore[arg-type]
    assert await reporter.report(uuid4(), "ANSWER_SAVED") is False
    assert direct.sent == []


# ---------- lookup for billing's expiry review ----------


async def test_lookup_returns_the_stored_event(database):  # noqa: F811
    scenario = scenarios()["succeeded"]
    await seed(database, scenario)
    reporter = UsageReporter(database, CAPABILITY, IntegrationEvents(database), mq_enabled=True)
    await reporter.report(scenario.request.id, "ANSWER_SAVED")
    assert await reporter.lookup(scenario.request.id) == ("REPORTED", example("succeeded"))


async def test_lookup_rebuilds_a_report_that_was_never_written(database):  # noqa: F811
    scenario = scenarios()["stale"]
    request_id = await seed(database, scenario)
    async with database.begin() as session:
        session.add(RequestTransition(
            request_id=request_id, from_state="RUNNING", to_state="FAILED", reason="STALE_REQUEST", actor="test",
        ))
    direct = FakeDirect()
    reporter = UsageReporter(
        database, CAPABILITY, IntegrationEvents(database), mq_enabled=True, direct=direct,  # type: ignore[arg-type]
    )
    assert await reporter.lookup(request_id) == ("REPORTED", example("stale"))
    [row] = await outbox_rows(database)
    assert (row.event_type, row.message_id) == (ROUTING_KEY, str(request_id))
    assert direct.sent == []  # billing is asking; it settles from the answer itself


async def test_lookup_of_a_running_unknown_or_unreported_request(database):  # noqa: F811
    scenario = scenarios()["succeeded"]
    request_id = await seed(database, scenario)
    reporter = UsageReporter(database, CAPABILITY, IntegrationEvents(database), mq_enabled=True)
    assert await reporter.lookup(uuid4()) == ("NOT_FOUND", None)
    async with database.begin() as session:
        await session.execute(update(AiRequest).where(AiRequest.id == request_id).values(state="RUNNING"))
    assert await reporter.lookup(request_id) == ("RUNNING", None)
    async with database.begin() as session:
        await session.execute(update(AiRequest).where(AiRequest.id == request_id).values(state="COMPLETED"))
    off = UsageReporter(database, CAPABILITY, IntegrationEvents(database), mq_enabled=False)
    assert await off.lookup(request_id) == ("DISABLED", None)
    assert await outbox_rows(database) == []


@pytest.mark.parametrize(
    ("state", "status", "body"),
    [
        (("REPORTED", {"requestId": "r"}), 200, {"state": "REPORTED", "event": {"requestId": "r"}}),
        (("RUNNING", None), 200, {"state": "RUNNING", "event": None}),
        (("DISABLED", None), 200, {"state": "DISABLED", "event": None}),
        (("NOT_FOUND", None), 404, None),
    ],
)
async def test_internal_usage_endpoint(state, status, body):
    async def lookup(_request_id):
        return state

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(internal_usage.router)
    app.state.container = SimpleNamespace(usage_reporter=SimpleNamespace(lookup=lookup))
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://orch") as client:
        response = await client.get(f"/internal/v1/usage-events/{uuid4()}")
    assert response.status_code == status
    if body is not None:
        assert response.json() == body
    else:
        assert response.json()["code"] == 40401
