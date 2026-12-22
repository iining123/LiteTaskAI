import asyncio
import json
import os
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import fakeredis.aioredis
import httpx
import pytest
import pytest_asyncio
from redis.asyncio import Redis

from billing_service import redis_keys
from billing_service.balances import BalanceService
from billing_service.errors import BillingError
from billing_service.main import create_app
from billing_service.policy.models import parse_policy
from billing_service.quota.models import Admit, Extend, Release
from billing_service.quota.service import QuotaService
from billing_service.subscriptions import SubscriptionService


class MemoryReservations:
    def __init__(self):
        self.rows = {}

    async def save(self, values):
        self.rows.setdefault(values["id"], SimpleNamespace(**values))

    async def get(self, rid):
        return self.rows.get(rid)

    async def status(self, rid, status):
        if self.rows[rid].status == "HELD":
            self.rows[rid].status = status

    async def granted(self, rid, value):
        self.rows[rid].granted = value

    async def expired(self, now):
        return [r for r in self.rows.values() if r.status == "HELD" and r.expires_at <= now]


@pytest_asyncio.fixture(params=["lua-emulator", "redis-service"])
async def state(request):
    url = os.getenv("BILLING_TEST_REDIS_URL")
    if request.param == "redis-service" and not url:
        pytest.skip("BILLING_TEST_REDIS_URL required for real Redis")
    redis = (
        Redis.from_url(url, decode_responses=True)
        if request.param == "redis-service"
        else fakeredis.aioredis.FakeRedis(decode_responses=True)
    )
    ws, user = uuid4(), uuid4()
    policy = parse_policy((Path(__file__).parents[1] / "config/billing.yaml").read_text())
    policies = SimpleNamespace(current=policy)
    row = SimpleNamespace(workspace_id=ws, plan_name="free", anchor_day=15, timezone="Australia/Sydney")
    repo = SimpleNamespace(
        get_or_create=AsyncMock(return_value=row), activate_due=AsyncMock(return_value=row)
    )
    subscriptions = SubscriptionService(repo, policies)
    caps = SimpleNamespace(get=AsyncMock(return_value=None), overrides=AsyncMock(return_value={}))
    balances = BalanceService(redis, subscriptions, caps, policies)
    reservations = MemoryReservations()
    events = Mock()
    quota = QuotaService(redis, subscriptions, balances, policies, events, reservations)
    period = subscriptions.period(row)[0]
    state = SimpleNamespace(
        redis=redis,
        ws=ws,
        user=user,
        quota=quota,
        balances=balances,
        caps=caps,
        repo=reservations,
        period=period,
        policies=policies,
        events=events,
    )
    yield state
    keys = [key async for key in redis.scan_iter(match=f"billing:{{{ws}}}:*")]
    if keys:
        await redis.delete(*keys)
    await redis.aclose()


def body(s, tokens=8000, request=None, user=None):
    return Admit(
        requestId=request or uuid4(),
        workspaceId=s.ws,
        userId=user or s.user,
        capability="AI_REQUEST",
        mode="CHAT",
        requestedTokens=tokens,
    )


async def admit(s, tokens=8000, request=None):
    return await s.quota.admit(body(s, tokens, request), "quota-test")


async def counters(s, period=None):
    return {k: int(v) for k, v in (await s.redis.hgetall(redis_keys.quota(s.ws, period or s.period))).items()}


async def test_concurrent_admission_never_overbooks(state):
    s = state
    await admit(s, 1)  # Initialize without a hold (below minimum).
    await s.redis.hset(redis_keys.quota(s.ws, s.period), "limit", 10000)
    results = await asyncio.gather(*(admit(s) for _ in range(100)))
    grants = [r["allowedTokens"] or 8000 for r in results if r["decision"] == "ALLOW"]
    assert sum(grants) <= 10000
    assert all(g >= 1000 for g in grants)
    assert (await counters(s))["held"] == sum(grants)


async def test_same_request_concurrently_holds_once(state):
    s = state
    request = uuid4()
    results = await asyncio.gather(*(admit(s, request=request) for _ in range(8)))
    assert all(r == results[0] for r in results)
    assert (await counters(s))["held"] == 8000
    assert len(s.repo.rows) == 1


async def test_personal_cap_partial_then_denial_and_zero(state):
    s = state
    s.caps.overrides.return_value = {s.user: 3000}
    result = await admit(s)
    assert result["allowedTokens"] == 3000
    assert (await admit(s))["reasonCode"] == 40203
    await s.quota.release(Release(reservationId=result["reservationId"], reason="USER_CANCELLED"), "test")
    await s.redis.hset(redis_keys.member(s.ws, s.user, s.period), "cap", 0)
    assert (await admit(s))["reasonCode"] == 40203


async def test_release_twice_and_then_late_charge(state):
    s = state
    request = uuid4()
    r = await admit(s, request=request)
    release = Release(reservationId=r["reservationId"], reason="USER_CANCELLED")
    await s.quota.release(release, "test")
    await s.quota.release(release, "test")
    assert (await counters(s))["held"] == 0
    result = await s.quota.scripts.settle(s.ws, s.user, request, s.period, r["reservationId"], 4321)
    assert result["releasedTokens"] == 0
    assert (await counters(s))["used"] == 4321
    for _ in range(3):
        await s.quota.scripts.settle(s.ws, s.user, request, s.period, r["reservationId"], 4321)
    assert (await counters(s))["used"] == 4321


async def test_extend_idempotent_and_journal_tracks_total(state):
    s = state
    r = await admit(s)
    b = Extend(reservationId=r["reservationId"], extendSeq=1, requestedTokens=2000)
    first = await s.quota.extend(b, "test")
    assert first == await s.quota.extend(b, "test")
    assert (await counters(s))["held"] == 10000
    journal = json.loads(await s.redis.hget(s.quota.scripts.prefix(s.ws) + "pending", r["reservationId"]))
    assert journal["granted"] == 10000
    assert s.repo.rows[r["reservationId"]].granted == 10000
    with pytest.raises(BillingError) as error:
        await s.quota.extend(b.model_copy(update={"extendSeq": 3}), "test")
    assert error.value.code == 40001


async def test_release_and_settle_race(state):
    s = state
    request = uuid4()
    r = await admit(s, request=request)
    await asyncio.gather(
        s.quota.release(Release(reservationId=r["reservationId"], reason="USER_CANCELLED"), "test"),
        s.quota.scripts.settle(s.ws, s.user, request, s.period, r["reservationId"], 9000),
    )
    q = await counters(s)
    assert q["held"] == 0 and q["used"] == 9000


async def test_platform_pays_only_unfreezes(state):
    s = state
    request = uuid4()
    r = await admit(s, request=request)
    await s.quota.scripts.settle(s.ws, s.user, request, s.period, r["reservationId"], 9000, charge=False)
    q = await counters(s)
    assert q["held"] == q["used"] == 0


async def test_cap_only_hash_preserved_and_overview_handoff(state):
    s = state
    s.caps.overrides.return_value = {s.user: 3000}
    await s.redis.hset(redis_keys.member(s.ws, s.user, s.period), "cap", 3000)
    r = await admit(s)
    view = await s.balances.overview(s.ws, s.user)
    assert view["workspace"] == {"limit": 1_000_000, "used": 0, "held": 3000, "available": 997_000}
    assert view["me"]["held"] == 3000 and view["me"]["cap"] == 3000
    members = await s.balances.members(s.ws)
    assert members["items"][0]["held"] == 3000
    await s.quota.release(Release(reservationId=r["reservationId"], reason="ANSWER_SAVED"), "test")
    view = await s.balances.overview(s.ws, s.user)
    assert view["workspace"]["held"] == 0 and view["me"]["cap"] == 3000


async def test_old_reservation_does_not_release_new_period(state):
    s = state
    r = await admit(s)
    new = "2099-01-15"
    await s.quota.scripts.init_period(s.ws, s.user, new, s.period, 200000, None, 4102444800, True)
    await s.quota.release(Release(reservationId=r["reservationId"], reason="USER_CANCELLED"), "test")
    assert (await counters(s, new))["held"] == 0
    assert (await counters(s))["held"] == 0


async def test_sql_failure_compensates_hold(state):
    s = state
    s.repo.save = AsyncMock(side_effect=RuntimeError("database unavailable"))
    with pytest.raises(RuntimeError):
        await admit(s)
    assert (await counters(s))["held"] == 0


async def test_expiry_recovers_orphan_even_if_reservation_key_expired(state):
    s = state
    r = await admit(s)
    rid = r["reservationId"]
    key = s.quota.scripts.prefix(s.ws) + "pending"
    journal = json.loads(await s.redis.hget(key, rid))
    journal["expires_at"] = (datetime.now(UTC) - timedelta(seconds=1)).isoformat()
    await s.redis.hset(key, rid, json.dumps(journal))
    await s.redis.delete(s.quota.scripts.prefix(s.ws) + "r:" + rid)
    s.repo.rows.clear()  # Simulate process death before the SQL insert.
    await s.quota.recover()
    assert (await counters(s))["held"] == 0
    assert s.repo.rows[rid].status == "EXPIRED"
    await s.quota.recover()
    assert (await counters(s))["held"] == 0


async def test_extend_after_release_rejected(state):
    s = state
    r = await admit(s)
    await s.quota.release(Release(reservationId=r["reservationId"], reason="USER_CANCELLED"), "test")
    with pytest.raises(BillingError) as error:
        await s.quota.extend(
            Extend(reservationId=r["reservationId"], extendSeq=1, requestedTokens=1000), "test"
        )
    assert error.value.code == 40401


async def test_http_contract_strict_validation_and_release(state):
    s = state
    runtime = SimpleNamespace(quota=s.quota)
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=create_app(runtime)), base_url="http://test"
    ) as c:
        payload = body(s).model_dump(mode="json")
        headers = {"X-Trace-Id": "contract-test", "X-Request-Source": "ai-orchestrator"}
        response = await c.post("/internal/v1/admit", json=payload, headers=headers)
        assert response.status_code == 200
        assert response.json() == (await c.post("/internal/v1/admit", json=payload, headers=headers)).json()
        for change in (
            {"requestedTokens": True},
            {"requestedTokens": "1000"},
            {"extra": 1},
            {"requestedTokens": 0},
        ):
            bad = await c.post("/internal/v1/admit", json={**payload, **change}, headers=headers)
            assert bad.status_code == 400 and bad.json()["code"] == 40001
        rid = response.json()["reservationId"]
        released = await c.post(
            "/internal/v1/release", json={"reservationId": rid, "reason": "USER_CANCELLED"}, headers=headers
        )
        assert released.status_code == 204 and released.content == b""
        assert (await c.post("/internal/v1/admit", json=payload)).status_code == 400


async def test_confirm_does_not_claim_success_without_ledger(state):
    from billing_service.quota.models import Confirm

    s = state
    b = Confirm(
        requestId=uuid4(),
        workspaceId=s.ws,
        userId=s.user,
        capability="AI_REQUEST",
        quantity=1,
        reservationId=None,
    )
    with pytest.raises(BillingError) as error:
        await s.quota.confirm(b, "test")
    assert error.value.code == 50301
    s.quota.confirm_handler = AsyncMock(return_value={"ledgerEntryId": "ledger-test"})
    assert await s.quota.confirm(b, "test") == {"ledgerEntryId": "ledger-test"}


async def test_response_fixture_handoff(state):
    s = state
    fixture_dir = Path(__file__).parents[2] / "contracts/fixtures/admit"

    def shape(value):
        if isinstance(value, dict):
            return {key: shape(item) for key, item in value.items()}
        if isinstance(value, list):
            return [shape(item) for item in value]
        return type(value).__name__

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=create_app(SimpleNamespace(quota=s.quota))), base_url="http://test"
    ) as client:
        headers = {"X-Trace-Id": "fixture-test"}
        for name, cap, limit in [
            ("allow", None, 200000),
            ("allow_partial", 3000, 200000),
            ("deny_40203", 0, 200000),
            ("deny_40201", None, 0),
        ]:
            await admit(s, 1)
            await s.redis.hset(redis_keys.quota(s.ws, s.period), "limit", limit)
            await s.redis.hset(redis_keys.member(s.ws, s.user, s.period), "cap", "" if cap is None else cap)
            response = await client.post(
                "/internal/v1/admit", json=body(s).model_dump(mode="json"), headers=headers
            )
            assert response.status_code == 200
            sample = json.loads((fixture_dir / f"{name}.json").read_text())
            assert shape(response.json()) == shape(sample)
            for key in ("decision", "reasonCode", "allowedTokens"):
                assert response.json()[key] == sample[key]
            if response.json()["reservationId"]:
                await s.quota.release(
                    Release(reservationId=response.json()["reservationId"], reason="ANSWER_SAVED"),
                    "fixture-test",
                )
        error = await client.post("/internal/v1/admit", json={}, headers=headers)
        sample = json.loads((fixture_dir / "error_400.json").read_text())
        assert error.status_code == 400
        assert shape(error.json())["data"]["fields"][0] == shape(sample)["data"]["fields"][0]
        assert set(error.json()) == set(sample)


async def test_settle_preserves_settings_and_p1_reads_usage(state):
    s = state
    request = uuid4()
    r = await admit(s, request=request)
    await s.redis.hset(redis_keys.member(s.ws, s.user, s.period), "cap", 50000)
    await s.quota.scripts.settle(s.ws, s.user, request, s.period, r["reservationId"], 4500)
    view = await s.balances.overview(s.ws, s.user)
    assert view["workspace"] == {"limit": 1_000_000, "used": 4500, "held": 0, "available": 995_500}
    assert (await s.redis.hget(redis_keys.member(s.ws, s.user, s.period), "cap")) == "50000"
    assert (await s.balances.members(s.ws))["items"][0]["used"] == 4500


async def test_cross_period_boundary_admissions_use_separate_keys(state):
    from billing_service.periods import compute_period

    s = state
    before = datetime(2026, 11, 14, 12, 59, 59, tzinfo=UTC)
    after = before + timedelta(seconds=1)
    period1, _, end1 = compute_period(15, "Australia/Sydney", before)
    period2, _, end2 = compute_period(15, "Australia/Sydney", after)
    assert period1 != period2
    for period, end in [(period1, end1), (period2, end2)]:
        await s.quota.scripts.init_period(
            s.ws,
            s.user,
            period,
            "2026-09-15",
            200000,
            None,
            int((end + timedelta(days=40)).timestamp()),
            True,
        )
        result = await s.quota.scripts.admit(
            s.ws, s.user, period, uuid4(), "r_" + uuid4().hex, 1000, 1000, "test", 1800, json.dumps({})
        )
        assert result["response"]["periodKey"] == period
    assert (await counters(s, period1))["held"] == 1000
    assert (await counters(s, period2))["held"] == 1000


async def test_period_carry_ignores_running_holds(state):
    s = state
    old = "2026-10-15"
    new = "2026-11-15"
    await s.redis.hset(redis_keys.quota(s.ws, old), mapping={"limit": 10000, "used": 9000, "held": 8000})
    await s.quota.scripts.init_period(s.ws, s.user, new, old, 200000, None, 4102444800, True)
    assert (await counters(s, new))["used"] == 0
    await s.redis.delete(redis_keys.quota(s.ws, new))
    await s.redis.hset(redis_keys.quota(s.ws, old), "used", 13000)
    await s.quota.scripts.init_period(s.ws, s.user, new, old, 200000, None, 4102444800, True)
    assert (await counters(s, new))["used"] == 3000


async def test_public_ensure_period_supports_unreserved_p3_settlement(state):
    s = state
    assert await s.quota.ensure_period(s.ws, s.user, s.period) == s.period
    request = uuid4()
    first = await s.quota.scripts.settle(s.ws, s.user, request, s.period, None, 1234)
    assert first["carriedTokens"] == 0 and first["carryPeriodKey"] is None
    await s.quota.ensure_period(s.ws, s.user, s.period)
    assert (await counters(s))["used"] == 1234
    other = await s.quota.scripts.settle(s.ws, s.user, uuid4(), s.period, None, 50)
    assert other["billableTokens"] == 50
    duplicate = await s.quota.scripts.settle(s.ws, s.user, request, s.period, None, 1234)
    assert duplicate == {**first, "duplicate": True}
    assert (await counters(s))["used"] == 1284


async def test_same_admission_id_changed_parameters_returns_400_without_extra_hold(state):
    s = state
    original = body(s)
    first = await s.quota.admit(original, "test")
    for patch in ({"requestedTokens": 9000}, {"userId": uuid4()}, {"mode": "DIRECT"}):
        with pytest.raises(BillingError) as error:
            await s.quota.admit(original.model_copy(update=patch), "test")
        assert error.value.code == 40001
    assert await s.quota.admit(original, "test") == first
    assert (await counters(s))["held"] == 8000


async def test_denied_admission_not_cached_and_same_id_can_retry(state):
    s = state
    s.caps.overrides.return_value = {s.user: 0}
    original = body(s)
    assert (await s.quota.admit(original, "test"))["decision"] == "DENY"
    assert not await s.redis.exists(s.quota.scripts.prefix(s.ws) + "req:" + str(original.requestId))
    await s.redis.hset(redis_keys.member(s.ws, s.user, s.period), "cap", 10000)
    assert (await s.quota.admit(original, "test"))["decision"] == "ALLOW"
    assert (await counters(s))["held"] == 8000


async def test_extend_sequence_changed_quantity_returns_400(state):
    s = state
    r = await admit(s)
    b = Extend(reservationId=r["reservationId"], extendSeq=1, requestedTokens=2000)
    await s.quota.extend(b, "test")
    with pytest.raises(BillingError) as error:
        await s.quota.extend(b.model_copy(update={"requestedTokens": 3000}), "test")
    assert error.value.code == 40001
    assert (await counters(s))["held"] == 10000


async def test_settlement_changed_parameters_returns_400(state):
    s = state
    await s.quota.ensure_period(s.ws, s.user, s.period)
    request = uuid4()
    await s.quota.scripts.settle(s.ws, s.user, request, s.period, None, 100)
    with pytest.raises(BillingError) as error:
        await s.quota.scripts.settle(s.ws, s.user, request, s.period, None, 101)
    assert error.value.code == 40001
    assert (await counters(s))["used"] == 100


async def test_unique_conflict_compensates_and_returns_contract_error(state):
    from sqlalchemy.exc import IntegrityError

    s = state
    s.repo.save = AsyncMock(
        side_effect=IntegrityError("INSERT reservations", {}, SimpleNamespace(sqlstate="23505"))
    )
    payload = body(s).model_dump(mode="json")
    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=create_app(SimpleNamespace(quota=s.quota))), base_url="http://test"
    ) as c:
        response = await c.post("/internal/v1/admit", json=payload, headers={"X-Trace-Id": "conflict-test"})
    assert response.status_code == 400 and response.json()["code"] == 40001
    assert (await counters(s))["held"] == 0
    assert await s.redis.hlen(s.quota.scripts.prefix(s.ws) + "pending") == 0
    assert not await s.redis.exists(s.quota.scripts.prefix(s.ws) + "req:" + payload["requestId"])


@pytest.mark.parametrize("amount,expected", [(5000, 0), (30000, 20000), (60000, 50000)])
async def test_atomic_late_carry_and_replay(state, amount, expected):
    s = state
    old, current = "2026-10-15", "2026-11-15"
    await s.quota.ensure_period(s.ws, s.user, old)
    await s.redis.hset(redis_keys.quota(s.ws, old), mapping={"limit": 100000, "used": 90000, "held": 0})
    await s.quota.ensure_period(s.ws, s.user, current)
    assert (await counters(s, current))["used"] == 0
    request = uuid4()
    first = await s.quota.scripts.settle(s.ws, s.user, request, old, None, amount, current_period_key=current)
    assert set(first) == {"duplicate", "billableTokens", "releasedTokens", "carriedTokens", "carryPeriodKey"}
    assert first["carriedTokens"] == expected
    assert first["carryPeriodKey"] == (current if expected else None)
    second = await s.quota.scripts.settle(
        s.ws, s.user, request, old, None, amount, current_period_key=current
    )
    assert second == {**first, "duplicate": True}
    assert (await counters(s, current))["used"] == expected
    assert await s.redis.hget(redis_keys.member(s.ws, s.user, current), "used") == "0"
    marker = json.loads(await s.redis.get(s.quota.scripts.prefix(s.ws) + "settled:" + str(request)))
    assert marker["carriedTokens"] == expected and marker["carryPeriodKey"] == first["carryPeriodKey"]


async def test_existing_debt_carries_only_increment_and_concurrent_settlements(state):
    s = state
    old, current = "2026-10-15", "2026-11-15"
    await s.quota.ensure_period(s.ws, s.user, old)
    await s.redis.hset(redis_keys.quota(s.ws, old), mapping={"limit": 100000, "used": 103000, "held": 0})
    await s.quota.ensure_period(s.ws, s.user, current)
    assert (await counters(s, current))["used"] == 3000
    results = await asyncio.gather(
        *(
            s.quota.scripts.settle(s.ws, s.user, uuid4(), old, None, 2000, current_period_key=current)
            for _ in range(5)
        )
    )
    assert sum(r["carriedTokens"] for r in results) == 10000
    assert (await counters(s, current))["used"] == 13000


async def test_invoice_and_platform_loss_do_not_carry(state):
    from billing_service.policy.models import BillingPolicy

    s = state
    old, current = "2026-10-15", "2026-11-15"
    for p in (old, current):
        await s.quota.ensure_period(s.ws, s.user, p)
    await s.redis.hset(redis_keys.quota(s.ws, old), mapping={"limit": 1000, "used": 1000, "held": 0})
    r = await s.quota.scripts.settle(
        s.ws, s.user, uuid4(), old, None, 5000, charge=False, current_period_key=current
    )
    assert r["carriedTokens"] == 0
    raw = s.policies.current.model_dump(mode="json")
    raw["policy"]["overage_settlement"] = "invoice"
    s.policies.current = BillingPolicy.model_validate(raw)
    r = await s.quota.scripts.settle(s.ws, s.user, uuid4(), old, None, 5000, current_period_key=current)
    assert r["carriedTokens"] == 0 and (await counters(s, current))["used"] == 0


async def test_missing_current_period_not_created_by_settle(state):
    s = state
    old, current = "2026-10-15", "2026-11-15"
    await s.quota.ensure_period(s.ws, s.user, old)
    await s.redis.hset(redis_keys.quota(s.ws, old), mapping={"limit": 1000, "used": 1000, "held": 0})
    r = await s.quota.scripts.settle(s.ws, s.user, uuid4(), old, None, 5000, current_period_key=current)
    assert r["carriedTokens"] == 0
    assert not await s.redis.exists(redis_keys.quota(s.ws, current))
    await s.quota.ensure_period(s.ws, s.user, current)
    assert (await counters(s, current))["used"] == 5000


async def test_config_lock_contention_returns_503_without_freezing(state):
    s = state
    lock = s.redis.lock(s.quota.scripts.prefix(s.ws) + "config-sync", timeout=60, thread_local=False)
    await lock.acquire()
    started = asyncio.get_running_loop().time()
    try:
        with pytest.raises(BillingError) as error:
            await admit(s)
        elapsed = asyncio.get_running_loop().time() - started
        assert error.value.code == 50301 and elapsed < 1.05
        assert not await s.redis.exists(redis_keys.quota(s.ws, s.period))
        assert await s.redis.hlen(s.quota.scripts.prefix(s.ws) + "pending") == 0
    finally:
        await lock.release()


async def test_slow_persistence_timeout_compensates_created_hold(state):
    s = state

    async def slow_save(values):
        await asyncio.sleep(2)

    s.repo.save = slow_save
    started = asyncio.get_running_loop().time()
    with pytest.raises(BillingError) as error:
        await admit(s)
    assert error.value.code == 50301
    assert asyncio.get_running_loop().time() - started < 1.05
    assert (await counters(s))["held"] == 0
    assert await s.redis.hlen(s.quota.scripts.prefix(s.ws) + "pending") == 0


async def test_confirm_rejects_unconfigured_capability_before_handler(state):
    from billing_service.quota.models import Confirm

    s = state
    s.quota.confirm_handler = AsyncMock(return_value={"ledgerEntryId": "test"})
    b = Confirm(
        requestId=uuid4(),
        workspaceId=s.ws,
        userId=s.user,
        capability="CREATE_TASK",
        quantity=1,
        reservationId=None,
    )
    with pytest.raises(BillingError) as error:
        await s.quota.confirm(b, "test")
    assert error.value.code == 40001
    s.quota.confirm_handler.assert_not_awaited()


async def test_request_lock_contention_does_not_freeze(state):
    s = state
    b = body(s)
    lock = s.redis.lock(
        s.quota.scripts.prefix(s.ws) + "op:" + str(b.requestId), timeout=60, thread_local=False
    )
    await lock.acquire()
    try:
        started = asyncio.get_running_loop().time()
        with pytest.raises(BillingError) as error:
            await s.quota.admit(b, "test")
        assert error.value.code == 50301 and asyncio.get_running_loop().time() - started < 1.05
        assert not await s.redis.exists(redis_keys.quota(s.ws, s.period))
    finally:
        await lock.release()


async def test_expired_server_deadline_never_creates_hold(state):
    s = state
    await s.quota.ensure_period(workspace_id=s.ws, user_id=s.user, period_key=s.period)
    with pytest.raises(BillingError) as error:
        await s.quota.scripts.admit(
            s.ws, s.user, s.period, uuid4(), "r_" + uuid4().hex, 1000, 1000, "test", 1800, "{}", deadline_ms=1
        )
    assert error.value.code == 50301 and (await counters(s))["held"] == 0


async def test_parameter_mismatch_has_request_id_field(state):
    s = state
    b = body(s)
    await s.quota.admit(b, "test")
    with pytest.raises(BillingError) as error:
        await s.quota.admit(b.model_copy(update={"requestedTokens": 9000}), "test")
    assert error.value.data["fields"][0]["path"] == "requestId"
