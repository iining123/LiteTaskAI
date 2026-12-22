"""P4 sender/receiver handoff and admission lifecycle regression tests.

Response cases below are provisional until P2 delivers its shared response fixtures.
"""

import asyncio
import json
import logging
import time
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

import httpx
import pytest

from ai_orchestrator.billing.events import BillingEvents
from ai_orchestrator.billing.http import HttpBilling
from ai_orchestrator.billing.noop import NoopBilling
from ai_orchestrator.core.config_models import ServiceConfig
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.core.tracing import trace_id_var
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.orchestration.state_machine import RequestState as S
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.persistence.repositories.requests import AdmissionResult
from tests.test_p1_orchestration import body

pytest_plugins = ["tests.test_p1_orchestration"]

FIXTURES = Path(__file__).parents[2] / "contracts" / "fixtures"


def response_case(**updates):
    return {
        "decision": "ALLOW", "reservationId": "r_p4_example", "allowedTokens": None,
        "reasonCode": None, "periodKey": "2026-11-03", "policyVersion": "2026-11-03.1",
        **updates,
    }


def handoff_case(name, **updates):
    path = FIXTURES / "admit" / name
    return json.loads(path.read_text(encoding="utf-8")) if path.exists() else response_case(**updates)


def adapter(client, timeout=1500):
    billing = HttpBilling()
    billing.configure(client, ServiceConfig(name="billing-service", base_url="http://billing", timeout_ms=timeout),
                      BillingEvents())
    return billing


def assert_structure(actual, sample):
    assert type(actual) is type(sample)
    if isinstance(sample, dict):
        assert actual.keys() == sample.keys()
        for key in sample:
            assert_structure(actual[key], sample[key])


def events(caplog, point):
    return [json.loads(r.message) for r in caplog.records if r.message.startswith('{')
            and json.loads(r.message).get("point") == point]


async def test_accept_sends_shared_request_and_initialization_failure_sends_release(setup, caplog):
    s = setup
    sent = []

    async def handle(request):
        sent.append((request.url.path, json.loads(request.content), request.headers))
        return httpx.Response(200, json=response_case()) if request.url.path.endswith("admit") else httpx.Response(204)

    req = body()
    s.requests.admit = AsyncMock(side_effect=RuntimeError("insert failed"))
    with caplog.at_level(logging.INFO):
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            s.o._billing = adapter(client)
            token = trace_id_var.set(s.user.trace_id)
            try:
                with pytest.raises(RuntimeError, match="insert failed"):
                    await s.o.accept(s.user, req)
            finally:
                trace_id_var.reset(token)
    for (path, payload, headers), name in zip(sent, ("admit", "release"), strict=True):
        assert path == f"/internal/v1/{name}"
        assert_structure(payload, json.loads((FIXTURES / name / "request.json").read_text()))
        assert headers["X-Trace-Id"] == s.user.trace_id
        assert headers["X-Request-Source"] == "ai-orchestrator"
    request = sent[0][1]
    assert request["requestId"] == str(uuid5(NAMESPACE_URL, f"{s.user.user_id}:{req.client_request_id}"))
    assert UUID(request["workspaceId"]) == s.o._access.require.return_value.workspace_id
    assert request["requestedTokens"] == min(s.o._config.budget.billing_hold_tokens,
                                             s.o._config.budget.profiles["default"].max_tokens)
    assert request["mode"] == "CHAT"
    assert sent[1][1] == {"reservationId": "r_p4_example", "reason": "ADMISSION_NOT_CREATED"}
    assert events(caplog, "orch.billing.admit")[0]["outcome"] == "OK"
    assert events(caplog, "orch.billing.release")[0]["outcome"] == "OK"
    assert all(v == 0 for k, v in s.redis.values.items() if "running" in k)


@pytest.mark.parametrize("case,expected", [
    (handoff_case("allow.json"), None),
    (handoff_case("allow_partial.json", allowedTokens=42000), None),
    (handoff_case("deny_40201.json", decision="DENY", reservationId=None, reasonCode=40201), 40201),
    (handoff_case("deny_40203.json", decision="DENY", reservationId=None, reasonCode=40203), 40203),
    (response_case(decision="DENY", reservationId=None), 40202),
])
async def test_response_handling_through_accept(setup, case, expected):
    s = setup
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: httpx.Response(200, json=case))) as client:
        s.o._billing = adapter(client)
        if expected:
            with pytest.raises(AiError) as caught:
                await s.o.accept(s.user, body())
            assert int(caught.value.code) == expected
            assert caught.value.code.http_status == 402
            assert not s.requests.admissions
        else:
            request_id = await s.o.accept(s.user, body())
            row = s.requests.rows[request_id]
            assert row.reservation_id == case["reservationId"]
            assert row.budget["max_tokens"] == (case["allowedTokens"] or s.o._config.budget.profiles["default"].max_tokens)


@pytest.mark.parametrize("failure", ["timeout", "connect", "500", "503", "400", "malformed"])
async def test_fail_open_accepts_without_reservation_and_records_reason(setup, failure, caplog):
    fields = [{"path": "requestedTokens", "problem": "must be >= 1"}]

    async def handle(request):
        if failure == "timeout":
            await asyncio.sleep(3)
        if failure == "connect":
            raise httpx.ConnectError("offline", request=request)
        if failure == "400":
            return httpx.Response(400, json={"code": 40001, "data": {"fields": fields}})
        if failure == "malformed":
            return httpx.Response(200, json={"decision": "ALLOW"})
        return httpx.Response(int(failure) if failure.isdigit() else 200, json=response_case())

    with caplog.at_level(logging.INFO):
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            setup.o._billing = adapter(client)
            started = time.monotonic()
            request_id = await setup.o.accept(setup.user, body())
            assert time.monotonic() - started < 2
    assert setup.requests.rows[request_id].reservation_id is None
    assert "billing_fail_open" in caplog.text
    event = events(caplog, "orch.billing.admit")[0]
    assert event["outcome"] == ("CONTRACT_ERROR" if failure in {"400", "malformed"} else "FAIL_OPEN")
    if failure == "400":
        assert event["detail"]["fields"] == fields


async def test_release_failure_logged_once_without_retry(caplog):
    calls = []

    def handle(request):
        calls.append(request)
        return httpx.Response(503)

    with caplog.at_level(logging.INFO):
        async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
            await adapter(client).release("reservation", "USER_CANCELLED")
    assert len(calls) == 1
    assert events(caplog, "orch.billing.release")[0]["outcome"] == "ERROR"


async def test_extend_wire_format_and_noop():
    def handle(request):
        assert json.loads(request.content) == {"reservationId": "r", "extendSeq": 2, "requestedTokens": 123}
        return httpx.Response(200, json={"decision": "ALLOW", "grantedTokens": 123, "reasonCode": None})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        result = await adapter(client).extend("r", 123, 2)
    assert result.granted_tokens == 123
    assert await NoopBilling().extend("r", 123, 2) == result


async def test_workspace_eleventh_rejected_and_terminal_cleanup_is_once(setup, caplog):
    s = setup
    workspace = s.o._access.require.return_value.workspace_id
    users = [UserContext(uuid4(), "member", "trace") for _ in range(11)]
    requests = await asyncio.gather(*(s.o.accept(u, body()) for u in users[:10]))
    with caplog.at_level(logging.INFO), pytest.raises(AiError) as caught:
        await s.o.accept(users[10], body())
    assert caught.value.code == ErrorCode.WORKSPACE_TOO_MANY_REQUESTS
    key = redis_keys.workspace_running(workspace)
    assert s.redis.values[key] == 10
    assert events(caplog, "orch.concurrency.reject")[0]["detail"] == {"running": 11, "limit": 10}
    for request_id in requests:
        await s.o.move_to(request_id, S.CANCELLED, reason="USER_CANCELLED")
        await s.o.move_to(request_id, S.CANCELLED, reason="USER_CANCELLED")
    assert s.redis.values[key] == 0
    assert all(s.redis.values[redis_keys.user_running(u.user_id)] == 0 for u in users)
    await s.o.accept(users[10], body())
    assert s.redis.values[key] == 1


async def test_initialization_after_insert_failure_frees_both_slots_once(setup):
    s = setup
    s.o._events.publish.side_effect = RuntimeError("redis offline")
    with pytest.raises(RuntimeError, match="redis offline"):
        await s.o.accept(s.user, body())
    assert all(v == 0 for k, v in s.redis.values.items() if "running" in k)
    s.o._billing.release.assert_awaited_once_with("reservation", "ADMISSION_FAILED")


async def test_duplicate_insert_never_releases_winners_reservation(setup):
    s = setup
    s.o._billing.idempotent_admission = True
    req = body()
    request_id = await s.o.accept(s.user, req)
    winner = s.requests.rows[request_id]
    s.requests.find_by_client_request_id = AsyncMock(return_value=None)
    s.requests.admit = AsyncMock(return_value=AdmissionResult(winner, False))
    assert await s.o.accept(s.user, req) == request_id
    s.o._billing.release.assert_not_awaited()
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 1
    workspace = s.o._access.require.return_value.workspace_id
    assert s.redis.values[redis_keys.workspace_running(workspace)] == 1


@pytest.mark.parametrize("maximum", [40000, 200000, 500000])
async def test_requested_hold_is_minimum_of_setting_and_profile(setup, maximum):
    s = setup
    budget = s.o._config.budget
    profile = budget.profiles["default"].model_copy(update={"max_tokens": maximum})
    s.o._config = s.o._config.model_copy(update={
        "budget": budget.model_copy(update={"profiles": {"default": profile}}),
    })
    await s.o.accept(s.user, body())
    assert s.o._billing.admit.call_args.args[0].max_tokens == min(budget.billing_hold_tokens, maximum)


async def test_noop_acceptance_and_full_cleanup(setup):
    s = setup
    s.o._billing = NoopBilling()
    request_id = await s.o.accept(s.user, body())
    assert s.requests.rows[request_id].reservation_id is None
    await s.o.move_to(request_id, S.CANCELLED, reason="USER_CANCELLED")
    assert all(v == 0 for k, v in s.redis.values.items() if "running" in k)
