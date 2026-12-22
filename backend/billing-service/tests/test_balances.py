import asyncio
from datetime import UTC, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
from uuid import uuid4

import fakeredis.aioredis
import pytest
import pytest_asyncio

from billing_service import redis_keys
from billing_service.balances import BalanceService
from billing_service.errors import BillingError
from billing_service.policy.models import BillingPolicy, parse_policy
from billing_service.subscriptions import SubscriptionService


class MemoryCaps:
    def __init__(self):
        self.rows = {}

    async def get(self, workspace_id, user_id):
        return self.rows.get((workspace_id, user_id))

    async def overrides(self, workspace_id):
        return {
            user: cap
            for (workspace, user), cap in self.rows.items()
            if workspace == workspace_id and user is not None
        }

    async def set(self, workspace_id, user_id, cap):
        if cap is None:
            self.rows.pop((workspace_id, user_id), None)
        else:
            self.rows[workspace_id, user_id] = cap


@pytest_asyncio.fixture
async def balances(monkeypatch):
    path = Path(__file__).resolve().parents[1] / "config" / "billing.yaml"
    policies = SimpleNamespace(current=parse_policy(path.read_text(encoding="utf-8")))
    workspace_id, user_id = uuid4(), uuid4()
    row = SimpleNamespace(
        workspace_id=workspace_id,
        plan_name="free",
        anchor_day=15,
        timezone="Australia/Sydney",
        pending_plan_name=None,
    )
    repository = SimpleNamespace(
        get_or_create=AsyncMock(return_value=row),
        activate_due=AsyncMock(return_value=row),
        list_all=AsyncMock(return_value=[row]),
    )
    now = datetime(2026, 11, 20, tzinfo=UTC)
    monkeypatch.setattr("time.time", lambda: now.timestamp())
    subscriptions = SubscriptionService(repository, policies, clock=lambda: now)
    caps = MemoryCaps()
    async with fakeredis.aioredis.FakeRedis(decode_responses=True) as redis:
        service = BalanceService(redis, subscriptions, caps, policies)
        yield SimpleNamespace(
            service=service,
            redis=redis,
            caps=caps,
            policies=policies,
            subscriptions=subscriptions,
            workspace_id=workspace_id,
            user_id=user_id,
            period_key="2026-11-15",
            row=row,
        )


def quota_key(state, period=None):
    return redis_keys.quota(state.workspace_id, period or state.period_key)


def member_key(state, user_id=None, period=None):
    return redis_keys.member(state.workspace_id, user_id or state.user_id, period or state.period_key)


@pytest.mark.asyncio
async def test_empty_overview_is_read_only_and_has_correct_local_period(balances):
    s = balances
    with patch.object(s.redis, "execute_command", wraps=s.redis.execute_command) as commands:
        result = await s.service.overview(s.workspace_id, s.user_id)
    assert result["workspace"] == {"limit": 1_000_000, "used": 0, "held": 0, "available": 1_000_000}
    assert result["me"] == {"cap": None, "capSource": None, "used": 0, "held": 0, "available": None}
    assert result["period"]["key"] == "2026-11-15"
    assert result["period"]["nextResetAt"] == "2026-12-15T00:00:00+11:00"
    assert await s.redis.dbsize() == 0
    assert {call.args[0].lower() for call in commands.call_args_list} <= {"hgetall"}


@pytest.mark.parametrize("settlement,expected_used", [("carry_over", 2000), ("invoice", 0)])
@pytest.mark.asyncio
async def test_missing_current_period_displays_previous_debt_without_initializing(
    balances, settlement, expected_used
):
    s = balances
    raw = s.policies.current.model_dump(mode="json")
    raw["policy"]["overage_settlement"] = settlement
    s.policies.current = BillingPolicy.model_validate(raw)
    previous = quota_key(s, "2026-10-15")
    old_values = {"limit": "200000", "used": "202000", "held": "1000"}
    await s.redis.hset(previous, mapping=old_values)
    result = await s.service.overview(s.workspace_id, s.user_id)
    assert result["workspace"]["used"] == expected_used
    assert result["workspace"]["available"] == 1_000_000 - expected_used
    assert await s.redis.exists(quota_key(s)) == 0
    assert await s.redis.hgetall(previous) == old_values
    assert await s.redis.dbsize() == 1


@pytest.mark.asyncio
async def test_existing_overview_reads_redis_and_does_not_reapply_carry(balances):
    s = balances
    team = {"limit": "200000", "used": "190000", "held": "15000"}
    personal = {"cap": "999", "used": "50", "held": "20"}
    await s.redis.hset(quota_key(s), mapping=team)
    await s.redis.hset(quota_key(s, "2026-10-15"), mapping={"limit": 200000, "used": 210000, "held": 0})
    await s.redis.hset(member_key(s), mapping=personal)
    await s.caps.set(s.workspace_id, None, 100)
    result = await s.service.overview(s.workspace_id, s.user_id)
    assert result["workspace"]["used"] == 190_000
    assert result["workspace"]["available"] == -5000
    assert result["me"] == {"cap": 100, "capSource": "DEFAULT", "used": 50, "held": 20, "available": 30}
    assert await s.redis.hgetall(quota_key(s)) == team
    assert await s.redis.hgetall(member_key(s)) == personal


@pytest.mark.asyncio
async def test_refresh_updates_limit_preserves_usage_and_quota_expiry(balances):
    s = balances
    await s.redis.hset(quota_key(s), mapping={"limit": 200000, "used": 12345, "held": 6000})
    await s.redis.expire(quota_key(s), 3600)
    # Existing quota counters should pick up the configured limit on reload.
    await s.service.refresh_workspace(s.workspace_id)
    assert await s.redis.hgetall(quota_key(s)) == {"limit": "1000000", "used": "12345", "held": "6000"}
    assert 3598 <= await s.redis.ttl(quota_key(s)) <= 3600


@pytest.mark.asyncio
async def test_refresh_never_initializes_absent_quota(balances):
    await balances.service.refresh_workspace(balances.workspace_id)
    assert await balances.redis.dbsize() == 0


@pytest.mark.asyncio
async def test_refresh_continues_after_busy_workspace_and_reports_failure(balances):
    s = balances
    busy_id = uuid4()
    busy_row = SimpleNamespace(**{**vars(s.row), "workspace_id": busy_id})
    rows = {busy_id: busy_row, s.workspace_id: s.row}
    repository = s.subscriptions.repository
    repository.list_all.return_value = [busy_row, s.row]
    repository.get_or_create.side_effect = lambda workspace_id, *args: rows[workspace_id]
    repository.activate_due.side_effect = lambda workspace_id, *args: rows[workspace_id]
    old_counters = {"limit": "200000", "used": "12345", "held": "6000"}
    busy_quota = redis_keys.quota(busy_id, s.period_key)
    await s.redis.hset(busy_quota, mapping=old_counters)
    await s.redis.hset(quota_key(s), mapping=old_counters)
    raw = s.policies.current.model_dump(mode="json")
    raw["plans"]["free"]["AI_REQUEST"]["quota"] = 500_000
    s.policies.current = BillingPolicy.model_validate(raw)
    holder = s.redis.lock(
        f"billing:{{{busy_id}}}:config-sync", timeout=60, blocking_timeout=0, thread_local=False
    )
    assert await holder.acquire()
    create_lock = s.redis.lock

    def immediate_lock(*args, **kwargs):
        return create_lock(*args, **{**kwargs, "blocking_timeout": 0})

    try:
        with patch.object(s.redis, "lock", side_effect=immediate_lock):
            with pytest.raises(BillingError) as caught:
                await s.service.refresh_all()
    finally:
        await holder.release()
    assert caught.value.code == 50301
    assert await s.redis.hgetall(busy_quota) == old_counters
    assert await s.redis.hgetall(quota_key(s)) == {**old_counters, "limit": "500000"}


@pytest.mark.asyncio
async def test_default_cap_updates_current_usage_preserves_overrides_and_old_period(balances):
    s = balances
    overridden = uuid4()
    normal = member_key(s)
    special = member_key(s, overridden)
    previous = member_key(s, period="2026-10-15")
    await s.redis.hset(normal, mapping={"cap": "100", "used": "23", "held": "7"})
    await s.redis.hset(special, mapping={"cap": "800", "used": "40", "held": "4"})
    await s.redis.hset(previous, mapping={"cap": "100", "used": "10", "held": "0"})
    await s.caps.set(s.workspace_id, overridden, 800)
    assert await s.service.set_cap(s.workspace_id, None, 200) == {"cap": 200}
    assert await s.redis.hgetall(normal) == {"cap": "200", "used": "23", "held": "7"}
    assert await s.redis.hgetall(special) == {"cap": "800", "used": "40", "held": "4"}
    assert await s.redis.hget(previous, "cap") == "100"
    assert await s.redis.ttl(normal) > 0
    assert await s.redis.exists(quota_key(s)) == 0


@pytest.mark.asyncio
async def test_clear_personal_cap_falls_back_to_default_and_preserves_usage(balances):
    s = balances
    await s.caps.set(s.workspace_id, None, 300)
    await s.service.set_cap(s.workspace_id, s.user_id, 500)
    await s.redis.hset(member_key(s), mapping={"used": 120, "held": 35})
    result = await s.service.set_cap(s.workspace_id, s.user_id, None)
    assert result == {"userId": str(s.user_id), "cap": 300, "capSource": "DEFAULT"}
    assert await s.redis.hgetall(member_key(s)) == {"cap": "300", "used": "120", "held": "35"}
    assert await s.caps.overrides(s.workspace_id) == {}


@pytest.mark.asyncio
async def test_clear_all_caps_means_unlimited_and_zero_is_explicit_override(balances):
    s = balances
    await s.service.set_cap(s.workspace_id, s.user_id, 0)
    await s.service.set_cap(s.workspace_id, None, 100)
    assert await s.redis.hget(member_key(s), "cap") == "0"
    await s.service.set_cap(s.workspace_id, None, None)
    assert await s.redis.hget(member_key(s), "cap") == "0"
    result = await s.service.set_cap(s.workspace_id, s.user_id, None)
    assert result["cap"] is None and result["capSource"] is None
    assert await s.redis.hget(member_key(s), "cap") == ""
    assert (await s.service.overview(s.workspace_id, s.user_id))["me"]["available"] is None


@pytest.mark.asyncio
async def test_members_includes_usage_and_overrides_excludes_default_only_and_sorts(balances):
    s = balances
    active, held, configured, inactive = [uuid4() for _ in range(4)]
    await s.redis.hset(member_key(s, active), mapping={"used": 100, "held": 0})
    await s.redis.hset(member_key(s, s.user_id), mapping={"used": 20, "held": 0})
    await s.redis.hset(member_key(s, held), mapping={"used": 0, "held": 7})
    await s.redis.hset(member_key(s, inactive), mapping={"used": 0, "held": 0, "cap": 200})
    await s.caps.set(s.workspace_id, configured, 0)
    await s.caps.set(s.workspace_id, None, 200)
    before = sorted(await s.redis.keys("*"))
    result = await s.service.members(s.workspace_id)
    assert result["periodKey"] == s.period_key
    assert [item["used"] for item in result["items"]] == [100, 20, 0, 0]
    assert {item["userId"] for item in result["items"]} == {
        str(x) for x in (active, s.user_id, held, configured)
    }
    explicit = next(item for item in result["items"] if item["userId"] == str(configured))
    assert explicit["cap"] == 0 and explicit["capSource"] == "MEMBER"
    assert sorted(await s.redis.keys("*")) == before


@pytest.mark.asyncio
async def test_members_returns_top_500_by_usage(balances):
    s = balances
    async with s.redis.pipeline() as pipeline:
        for count in range(1, 502):
            pipeline.hset(member_key(s, uuid4()), mapping={"used": count, "held": 0})
        await pipeline.execute()
    result = await s.service.members(s.workspace_id)
    assert len(result["items"]) == 500
    assert result["items"][0]["used"] == 501
    assert result["items"][-1]["used"] == 2


@pytest.mark.parametrize("value", ["-1", "invalid", "1.5"])
@pytest.mark.asyncio
async def test_corrupt_counters_fail_instead_of_showing_balance(balances, value):
    s = balances
    await s.redis.hset(quota_key(s), mapping={"limit": "200000", "used": value, "held": "0"})
    with pytest.raises(BillingError) as caught:
        await s.service.overview(s.workspace_id, s.user_id)
    assert caught.value.code == 50302


@pytest.mark.parametrize("period", ["2026-10-15", "2026-11-15"])
@pytest.mark.asyncio
async def test_incomplete_quota_is_not_treated_as_zero_limit(balances, period):
    s = balances
    await s.redis.hset(quota_key(s, period), mapping={"used": 100, "held": 0})
    with pytest.raises(BillingError) as caught:
        await s.service.overview(s.workspace_id, s.user_id)
    assert caught.value.code == 50302


@pytest.mark.asyncio
async def test_refresh_and_cap_change_across_instances_do_not_overwrite_new_cap(balances):
    s = balances
    await s.caps.set(s.workspace_id, None, 100)
    await s.redis.hset(member_key(s), mapping={"cap": 100, "used": 20, "held": 5})
    captured, release = asyncio.Event(), asyncio.Event()
    get_cap = s.caps.get

    async def read_cap(workspace_id, user_id):
        value = await get_cap(workspace_id, user_id)
        if not captured.is_set():
            captured.set()
            await release.wait()
        return value

    s.caps.get = read_cap
    other = BalanceService(s.redis, s.subscriptions, s.caps, s.policies)
    refresh = asyncio.create_task(s.service.refresh_workspace(s.workspace_id))
    await asyncio.wait_for(captured.wait(), timeout=1)
    change = asyncio.create_task(other.set_cap(s.workspace_id, s.user_id, 500))
    try:
        await asyncio.sleep(0.02)
        assert not change.done()
    finally:
        release.set()
        await asyncio.wait_for(asyncio.gather(refresh, change), timeout=2)
    assert await s.redis.hgetall(member_key(s)) == {"cap": "500", "used": "20", "held": "5"}
    assert await s.caps.get(s.workspace_id, s.user_id) == 500


@pytest.mark.parametrize("used,held,expected", [(90000, 50000, 0), (103000, 8000, 3000), (150000, 0, 50000)])
async def test_preview_excludes_holds_and_preserves_previous_counters(balances, used, held, expected):

    s = balances
    previous = quota_key(s, "2026-10-15")
    old = {"limit": "100000", "used": str(used), "held": str(held)}
    await s.redis.hset(previous, mapping=old)
    preview = await s.service.overview(s.workspace_id, s.user_id)
    assert preview["workspace"] == {
        "limit": 1_000_000,
        "used": expected,
        "held": 0,
        "available": 1_000_000 - expected,
    }
    assert preview["me"]["used"] == 0
    assert not await s.redis.exists(quota_key(s))
    assert await s.redis.hgetall(previous) == old
