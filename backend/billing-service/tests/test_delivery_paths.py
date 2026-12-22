"""Billing v1.1: usage over HTTP (path 1), the expiry review and the settlement health counters.

Uses the PostgreSQL-backed settlement fixture, so BILLING_TEST_DATABASE_URL is required.
"""

import asyncio
import json
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from uuid import UUID

import httpx
import pytest
from sqlalchemy import func, select
from test_persistence import database  # noqa: F401
from test_settlement_postgres import pytestmark, sample, settlement, used  # noqa: F401

from billing_service.main import create_app
from billing_service.quota.models import Admit, Release
from billing_service.settlement.repository import LedgerEntry
from billing_service.settlement.review import ExpiryReview, ExpiryReviewer

PERIOD = "2026-11-15"  # the fixture clock is 2026-11-16, the workspace anchor day 15


def app_client(state):
    container = SimpleNamespace(settlements=state.service, consumer=None)
    app = create_app(container)
    return httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://billing")


async def ledger_count(state):
    async with state.database.sessions() as session:
        return await session.scalar(select(func.count()).select_from(LedgerEntry))


# ---------- path 1: POST /internal/v1/usage ----------


async def test_http_and_mq_deliveries_settle_once(settlement):  # noqa: F811
    payload = await sample(settlement)
    async with app_client(settlement) as client:
        first = await client.post("/internal/v1/usage", json=payload, headers={"X-Trace-Id": "t-http"})
        again = await client.post("/internal/v1/usage", json=payload, headers={"X-Trace-Id": "t-http"})
    assert first.status_code == again.status_code == 200
    assert first.json() == again.json() and "ledgerEntryId" in first.json()
    # The MQ copy arrives later and changes nothing.
    assert await settlement.service.process(json.loads(json.dumps(payload)), "t-mq") == first.json()
    assert await ledger_count(settlement) == 1
    assert await used(settlement, payload) == sum(payload["totals"].values())
    channels = [
        call.args[3].get("channel")
        for call in settlement.service.events.record.call_args_list
        if call.args[0] == "billing.event_received" and call.args[1] == "OK"
    ]
    assert channels == ["HTTP", "HTTP", "MQ"]


async def test_http_and_mq_arriving_together_settle_once(settlement):  # noqa: F811
    payload = await sample(settlement)
    async with app_client(settlement) as client:
        results = await asyncio.gather(
            client.post("/internal/v1/usage", json=payload, headers={"X-Trace-Id": "t"}),
            settlement.service.process(dict(payload), "t-mq"),
        )
    assert results[0].status_code == 200 and results[0].json() == results[1]
    assert await ledger_count(settlement) == 1


@pytest.mark.parametrize(
    ("body", "path"),
    [("not json", "body"), ("[]", "body"), (json.dumps({"schemaVersion": 1}), "requestId")],
)
async def test_http_rejects_invalid_events_with_40001(settlement, body, path):  # noqa: F811
    async with app_client(settlement) as client:
        response = await client.post(
            "/internal/v1/usage",
            content=body,
            headers={"X-Trace-Id": "t", "Content-Type": "application/json"},
        )
    assert response.status_code == 400 and response.json()["code"] == 40001
    assert path in {field["path"] for field in response.json()["data"]["fields"]}
    assert await ledger_count(settlement) == 0


async def test_http_rejects_different_content_for_a_settled_request(settlement):  # noqa: F811
    payload = await sample(settlement)
    await settlement.service.process(payload, "t")
    changed = dict(payload, totals=dict(payload["totals"], output=payload["totals"]["output"] + 1))
    async with app_client(settlement) as client:
        response = await client.post("/internal/v1/usage", json=changed, headers={"X-Trace-Id": "t"})
    assert response.status_code == 400 and response.json()["code"] == 40001


async def test_http_requires_a_trace_id(settlement):  # noqa: F811
    payload = await sample(settlement)
    async with app_client(settlement) as client:
        response = await client.post("/internal/v1/usage", json=payload)
    assert response.status_code == 400
    assert await ledger_count(settlement) == 0


# ---------- expiry review ----------


class Orchestrator:
    """Answers GET /internal/v1/usage-events/{id} the way the test sets it up."""

    def __init__(self):
        self.answers = {}
        self.calls = []

    def handler(self, request):
        request_id = request.url.path.rsplit("/", 1)[1]
        self.calls.append(request_id)
        answer = self.answers.get(request_id, (404, {"code": 40401}))
        if isinstance(answer, Exception):
            raise answer
        status, body = answer
        return httpx.Response(status, json=body)


async def expired_request(state, name="succeeded"):
    """A request whose reservation expired with no usage settled: the lost-report case."""
    payload = await sample(state, name)
    payload.update(startedAt="2026-11-16T00:00:00Z", finishedAt="2026-11-16T00:01:00Z")
    response = await state.quota.admit(
        Admit(
            requestId=payload["requestId"],
            workspaceId=payload["workspaceId"],
            userId=payload["userId"],
            capability="AI_REQUEST",
            mode="CHAT",
            requestedTokens=8000,
        ),
        "test",
    )
    payload["reservationId"] = response["reservationId"]
    await state.quota.release(
        Release(reservationId=response["reservationId"], reason="STALE_REQUEST"), "expiry", True
    )
    assert (await state.quota.repository.get(response["reservationId"])).status == "EXPIRED"
    return payload


def reviewer(state, orchestrator, now=None):
    clock = {"now": now or datetime.now(UTC)}
    http = httpx.AsyncClient(transport=httpx.MockTransport(orchestrator.handler))
    instance = ExpiryReviewer(
        state.database.sessions,
        state.service,
        http,
        "http://orch",
        state.service.events,
        lambda: clock["now"],
    )
    return instance, clock


async def review_row(state, reservation_id):
    async with state.database.sessions() as session:
        return await session.get(ExpiryReview, reservation_id)


async def test_lost_report_is_recovered_from_the_orchestrator(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = (200, {"state": "REPORTED", "event": payload})
    job, _ = reviewer(settlement, orchestrator)

    assert await job.run_once() == [("RECOVERED", "SETTLED_FROM_REVIEW")]
    assert await used(settlement, payload, PERIOD) == sum(payload["totals"].values())
    assert (await settlement.quota.repository.get(payload["reservationId"])).status == "SETTLED"
    row = await review_row(settlement, payload["reservationId"])
    assert (row.status, row.attempts) == ("RECOVERED", 1)
    # Nothing left to review, and a late MQ copy is a duplicate.
    assert await job.run_once() == []
    await settlement.service.process(payload, "late-mq")
    assert await ledger_count(settlement) == 1


async def test_review_resolves_when_a_late_delivery_got_there_first(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    job, _ = reviewer(settlement, Orchestrator())
    assert await job.discover() == 1
    await settlement.service.process(payload, "late-mq")
    assert await job.run_once() == [("RESOLVED", "ALREADY_SETTLED")]
    assert await ledger_count(settlement) == 1


async def test_running_request_is_checked_again_then_reported_after_a_day(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = (200, {"state": "RUNNING", "event": None})
    job, clock = reviewer(settlement, orchestrator)

    assert await job.run_once() == [("PENDING", "RUNNING")]
    assert await job.run_once() == []  # not due yet
    clock["now"] += job.RUNNING_RECHECK
    assert await job.run_once() == [("PENDING", "RUNNING")]
    clock["now"] += job.MAX_AGE + timedelta(hours=1)
    assert await job.run_once() == [("UNVERIFIABLE", "STILL_RUNNING")]
    assert await ledger_count(settlement) == 0


async def test_unknown_request_is_unverifiable(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    job, _ = reviewer(settlement, Orchestrator())
    assert await job.run_once() == [("UNVERIFIABLE", "UNKNOWN_TO_ORCHESTRATOR")]
    outcomes = [
        call.args[1]
        for call in settlement.service.events.record.call_args_list
        if call.args[0] == "billing.expiry_review"
    ]
    assert outcomes == ["MISMATCH"]
    assert (await review_row(settlement, payload["reservationId"])).status == "UNVERIFIABLE"


async def test_unreachable_orchestrator_is_retried_with_backoff(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = httpx.ConnectError("down")
    job, clock = reviewer(settlement, orchestrator)

    assert await job.run_once() == [("PENDING", "ConnectError")]
    row = await review_row(settlement, payload["reservationId"])
    assert row.next_check_at - clock["now"] == timedelta(minutes=1)
    clock["now"] = row.next_check_at
    assert await job.run_once() == [("PENDING", "ConnectError")]
    assert (await review_row(settlement, payload["reservationId"])).next_check_at - clock["now"] == timedelta(
        minutes=2
    )
    # The orchestrator comes back with the event.
    orchestrator.answers[payload["requestId"]] = (200, {"state": "REPORTED", "event": payload})
    clock["now"] += timedelta(minutes=2)
    assert await job.run_once() == [("RECOVERED", "SETTLED_FROM_REVIEW")]


async def test_event_for_another_request_is_not_settled(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    other = await sample(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = (200, {"state": "REPORTED", "event": other})
    job, _ = reviewer(settlement, orchestrator)
    assert await job.run_once() == [("UNVERIFIABLE", "IDENTITY_MISMATCH")]
    assert await ledger_count(settlement) == 0


async def test_reporting_disabled_closes_the_review_without_charging(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = (200, {"state": "DISABLED", "event": None})
    job, _ = reviewer(settlement, orchestrator)
    assert await job.run_once() == [("RESOLVED", "REPORTING_DISABLED")]
    assert await ledger_count(settlement) == 0


async def test_two_replicas_never_review_the_same_reservation_together(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    orchestrator = Orchestrator()
    orchestrator.answers[payload["requestId"]] = (200, {"state": "REPORTED", "event": payload})
    first, _ = reviewer(settlement, orchestrator)
    second, _ = reviewer(settlement, orchestrator)
    results = await asyncio.gather(first.run_once(), second.run_once())
    assert sorted(len(items) for items in results) == [0, 1]
    assert orchestrator.calls == [payload["requestId"]]


async def test_settled_and_released_reservations_are_not_reviewed(settlement):  # noqa: F811
    payload = await sample(settlement)
    response = await settlement.quota.admit(
        Admit(
            requestId=payload["requestId"],
            workspaceId=payload["workspaceId"],
            userId=payload["userId"],
            capability="AI_REQUEST",
            mode="CHAT",
            requestedTokens=8000,
        ),
        "test",
    )
    await settlement.quota.release(
        Release(reservationId=response["reservationId"], reason="USER_CANCELLED"), "t"
    )
    job, _ = reviewer(settlement, Orchestrator())
    assert await job.discover() == 0


# ---------- health counters ----------


async def test_health_counts_reviews_and_unapplied_events(settlement):  # noqa: F811
    payload = await expired_request(settlement)
    job, _ = reviewer(settlement, Orchestrator())
    await job.run_once()  # 404 -> UNVERIFIABLE
    async with app_client(settlement) as client:
        response = await client.get("/internal/v1/health/settlement")
    assert response.status_code == 200
    body = response.json()
    assert body["expiredLast24h"] >= 1 and body["unverifiable"] == 1
    assert body["reviewsPending"] == 0 and body["unappliedEvents"] == 0
    assert body["deadLetters"] is None
    assert UUID(payload["requestId"])
