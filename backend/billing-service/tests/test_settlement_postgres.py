import asyncio
import json
import os
from datetime import UTC, date, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import UUID, uuid4

import fakeredis.aioredis
import pytest
import pytest_asyncio
from redis.asyncio import Redis
from sqlalchemy import func, select, text
from sqlalchemy.exc import DBAPIError
from test_persistence import database  # noqa: F401

from billing_service import redis_keys
from billing_service.balances import BalanceService
from billing_service.errors import BillingError
from billing_service.policy.models import parse_policy
from billing_service.quota.models import Admit, Confirm, Release
from billing_service.quota.repository import ReservationsRepository
from billing_service.quota.service import QuotaService
from billing_service.settlement.consumer import UsageConsumer
from billing_service.settlement.repository import LedgerEntry, UsageEvent
from billing_service.settlement.service import SettlementService
from billing_service.subscriptions import SubscriptionService

pytestmark = [
    pytest.mark.asyncio,
    pytest.mark.skipif(
        not os.getenv("BILLING_TEST_DATABASE_URL"), reason="BILLING_TEST_DATABASE_URL required"
    ),
]
FIXTURES = Path(__file__).parents[2] / "contracts/fixtures/usage_recorded"


@pytest_asyncio.fixture(params=["lua-emulator", "redis-service"])
async def settlement(database, request):  # noqa: F811
    if request.param == "redis-service" and not os.getenv("BILLING_TEST_REDIS_URL"):
        pytest.skip("BILLING_TEST_REDIS_URL required")
    redis = (
        fakeredis.aioredis.FakeRedis(decode_responses=True)
        if request.param == "lua-emulator"
        else Redis.from_url(os.environ["BILLING_TEST_REDIS_URL"], decode_responses=True)
    )
    policies = SimpleNamespace(
        current=parse_policy((Path(__file__).parents[1] / "config/billing.yaml").read_text())
    )
    events = Mock()
    subscriptions = SubscriptionService(
        database.subscriptions, policies, clock=lambda: datetime(2026, 11, 16, tzinfo=UTC)
    )
    balances = BalanceService(redis, subscriptions, database.caps, policies)
    quota = QuotaService(
        redis, subscriptions, balances, policies, events, ReservationsRepository(database.sessions)
    )
    service = SettlementService(database.sessions, quota, subscriptions, policies, events)
    quota.confirm_handler = service.confirm
    yield SimpleNamespace(
        service=service,
        quota=quota,
        redis=redis,
        database=database,
        subscriptions=subscriptions,
        policies=policies,
    )
    for subscription in await database.subscriptions.list_all():
        keys = [key async for key in redis.scan_iter(match=f"billing:{{{subscription.workspace_id}}}:*")]
        if keys:
            await redis.delete(*keys)
    await redis.aclose()


async def sample(state, name="succeeded"):
    payload = json.loads((FIXTURES / f"{name}.json").read_text())
    payload.update(requestId=str(uuid4()), workspaceId=str(uuid4()), userId=str(uuid4()), reservationId=None)
    await state.database.subscriptions.get_or_create(
        UUID(payload["workspaceId"]), "free", 15, "Australia/Sydney"
    )
    return payload


async def used(state, payload, period="2026-10-15"):
    return int(await state.redis.hget(redis_keys.quota(UUID(payload["workspaceId"]), period), "used"))


@pytest.mark.parametrize("name", ["succeeded", "partial", "cancelled", "failed", "stale", "admission_failed"])
async def test_p5_samples_triple_delivery_one_ledger_one_charge(settlement, name):
    payload = await sample(settlement, name)
    results = [await settlement.service.process(payload, "test") for _ in range(3)]
    assert results[0] == results[1] == results[2]
    async with settlement.database.sessions() as session:
        entries = list((await session.scalars(select(LedgerEntry))).all())
    assert len(entries) == 1
    expected = 0 if payload["status"] == "FAILED" else sum(payload["totals"].values())
    assert await used(settlement, payload) == expected
    assert entries[0].period_key == "2026-10-15"


async def test_restart_after_ledger_commit_replays_p2_settle(settlement, monkeypatch):
    payload = await sample(settlement)
    real = settlement.quota.scripts.settle
    monkeypatch.setattr(settlement.quota.scripts, "settle", AsyncMock(side_effect=RuntimeError("crash")))
    with pytest.raises(RuntimeError):
        await settlement.service.process(payload, "test")
    async with settlement.database.sessions() as session:
        assert await session.scalar(select(func.count()).select_from(LedgerEntry)) == 1
        assert (await session.get(UsageEvent, UUID(payload["requestId"]))).applied_at is None
    monkeypatch.setattr(settlement.quota.scripts, "settle", real)
    await settlement.service.process(payload, "redelivery")
    assert await used(settlement, payload) == sum(payload["totals"].values())


async def test_crash_after_lua_before_application_commit(settlement, monkeypatch):
    payload = await sample(settlement)
    real = settlement.quota.scripts.settle

    async def settle_then_crash(*args, **kwargs):
        await real(*args, **kwargs)
        raise RuntimeError("death after Redis")

    monkeypatch.setattr(settlement.quota.scripts, "settle", settle_then_crash)
    with pytest.raises(RuntimeError):
        await settlement.service.process(payload, "test")
    monkeypatch.setattr(settlement.quota.scripts, "settle", real)
    await settlement.service.process(payload, "redelivery")
    assert await used(settlement, payload) == sum(payload["totals"].values())


async def test_concurrent_delivery_and_parameter_reuse(settlement):
    payload = await sample(settlement)
    await asyncio.gather(*(settlement.service.process(payload, "test") for _ in range(3)))
    with pytest.raises(BillingError):
        await settlement.service.process(payload | {"status": "CANCELLED"}, "bad")
    assert await used(settlement, payload) == sum(payload["totals"].values())


async def test_confirm_installs_into_p2_and_recovers(settlement, monkeypatch):
    payload = await sample(settlement)
    body = Confirm(
        requestId=payload["requestId"],
        workspaceId=payload["workspaceId"],
        userId=payload["userId"],
        capability="AI_REQUEST",
        quantity=1234,
        reservationId=None,
    )
    real = settlement.quota.scripts.settle
    monkeypatch.setattr(settlement.quota.scripts, "settle", AsyncMock(side_effect=RuntimeError("crash")))
    with pytest.raises(RuntimeError):
        await settlement.quota.confirm(body, "test")
    monkeypatch.setattr(settlement.quota.scripts, "settle", real)
    result = await settlement.quota.confirm(body, "test")
    assert await settlement.quota.confirm(body, "again") == result
    assert await used(settlement, payload, "2026-11-15") == 1234


async def test_reconciliation_finds_corruption_and_rebuilds_redis_loss(settlement):
    payload = await sample(settlement)
    payload.update(startedAt="2026-11-16T00:00:00Z", finishedAt="2026-11-16T00:01:00Z")
    await settlement.service.process(payload, "test")
    key = redis_keys.quota(UUID(payload["workspaceId"]), "2026-11-15")
    await settlement.redis.hset(key, "used", 999999)
    assert any(await settlement.service.reconcile(False))
    assert await used(settlement, payload, "2026-11-15") == 999999
    await settlement.service.reconcile(True)
    assert await used(settlement, payload, "2026-11-15") == sum(payload["totals"].values())
    keys = [key async for key in settlement.redis.scan_iter(match=f"billing:{{{payload['workspaceId']}}}:*")]
    await settlement.redis.delete(*keys)
    await settlement.service.reconcile(True)
    assert await used(settlement, payload, "2026-11-15") == sum(payload["totals"].values())
    await settlement.service.process(payload, "after Redis loss")
    assert await used(settlement, payload, "2026-11-15") == sum(payload["totals"].values())


async def test_cancel_after_release_charges_actual_and_marks_settled(settlement):
    payload = await sample(settlement, "cancelled")
    payload.update(startedAt="2026-11-16T00:00:00Z", finishedAt="2026-11-16T00:01:00Z")
    response = await settlement.quota.admit(
        Admit(
            requestId=payload["requestId"],
            workspaceId=payload["workspaceId"],
            userId=payload["userId"],
            capability="AI_REQUEST",
            mode="CHAT",
            requestedTokens=100000,
        ),
        "test",
    )
    payload["reservationId"] = response["reservationId"]
    await settlement.quota.release(
        Release(reservationId=response["reservationId"], reason="USER_CANCELLED"), "test"
    )
    await settlement.service.process(payload, "test")
    assert (await settlement.quota.repository.get(response["reservationId"])).status == "SETTLED"
    assert await used(settlement, payload, "2026-11-15") == sum(payload["totals"].values())


async def test_platform_loss_report_and_append_only_ledger(settlement):
    payload = await sample(settlement, "failed")
    await settlement.service.process(payload, "test")
    report = await settlement.service.platform_loss(date(2026, 11, 1), date(2026, 11, 30))
    assert report["items"]
    assert {row["terminationReason"] for row in report["items"]} == {"REQUEST_FAILED"}
    with pytest.raises(DBAPIError, match="append only"):
        async with settlement.database.sessions.begin() as session:
            await session.execute(text("DELETE FROM ledger_entries"))


async def test_late_overdraft_carries_once_without_charging_current_member(settlement):
    payload = await sample(settlement)
    ws, user = UUID(payload["workspaceId"]), UUID(payload["userId"])
    await settlement.quota.ensure_period(ws, user, "2026-11-15")
    # Go 50,000 tokens over the current free workspace allowance.
    payload["totals"] = dict(inputCacheHit=0, inputCacheMiss=0, output=1_050_000, reasoning=0)
    await settlement.service.process(payload, "test")
    await settlement.service.process(payload, "repeat")
    assert await used(settlement, payload, "2026-11-15") == 50000
    assert int(await settlement.redis.hget(redis_keys.member(ws, user, "2026-11-15"), "used")) == 0
    async with settlement.database.sessions() as session:
        carry = await session.scalar(select(LedgerEntry).where(LedgerEntry.entry_type == "OVERAGE_CARRY"))
        assert carry.billable_tokens == 50000
    await settlement.service.reconcile(True)
    assert await used(settlement, payload, "2026-11-15") == 50000


async def test_uninitialized_next_cycle_recovers_debt_from_ledger(settlement):
    payload = await sample(settlement)
    payload["totals"] = dict(inputCacheHit=0, inputCacheMiss=0, output=1_050_000, reasoning=0)
    await settlement.service.process(payload, "test")
    await settlement.service.reconcile(True)
    assert await used(settlement, payload, "2026-11-15") == 50000


async def test_rebuild_outstanding_reservation_can_still_release(settlement):
    payload = await sample(settlement)
    response = await settlement.quota.admit(
        Admit(
            requestId=payload["requestId"],
            workspaceId=payload["workspaceId"],
            userId=payload["userId"],
            capability="AI_REQUEST",
            mode="CHAT",
            requestedTokens=10000,
        ),
        "test",
    )
    keys = [key async for key in settlement.redis.scan_iter(match=f"billing:{{{payload['workspaceId']}}}:*")]
    await settlement.redis.delete(*keys)
    await settlement.service.reconcile(True)
    await settlement.quota.release(
        Release(reservationId=response["reservationId"], reason="USER_CANCELLED"), "test"
    )
    key = redis_keys.quota(UUID(payload["workspaceId"]), "2026-11-15")
    assert int(await settlement.redis.hget(key, "held")) == 0


async def test_partial_redis_loss_between_lua_and_durable_marker(settlement, monkeypatch):
    payload = await sample(settlement)
    real = settlement.quota.scripts.settle

    async def crash(*args, **kwargs):
        await real(*args, **kwargs)
        raise RuntimeError("crash")

    monkeypatch.setattr(settlement.quota.scripts, "settle", crash)
    with pytest.raises(RuntimeError):
        await settlement.service.process(payload, "test")
    await settlement.redis.delete(redis_keys.quota(UUID(payload["workspaceId"]), "2026-10-15"))
    monkeypatch.setattr(settlement.quota.scripts, "settle", real)
    await settlement.service.process(payload, "retry")
    assert await used(settlement, payload) == sum(payload["totals"].values())


@pytest.mark.skipif(not os.getenv("BILLING_TEST_RABBITMQ_URL"), reason="Dedicated RabbitMQ URL required")
async def test_real_mq_delivery_and_dead_letter(settlement):
    import aio_pika

    url = os.environ["BILLING_TEST_RABBITMQ_URL"]
    payload = await sample(settlement)
    consumer = UsageConsumer(url, settlement.service, Mock())
    task = asyncio.create_task(consumer.run())
    try:
        async with await aio_pika.connect_robust(url) as connection:
            channel = await connection.channel()
            exchange = await channel.declare_exchange(
                "ai.event.exchange", aio_pika.ExchangeType.TOPIC, durable=True
            )
            for _ in range(100):
                if consumer.settlements.events.record.called:
                    break
                # Wait for the consumer topology using a publisher-side passive declaration.
                try:
                    check = await connection.channel()
                    await check.declare_queue("billing.usage.recorded", passive=True)
                    await check.close()
                    break
                except aio_pika.exceptions.ChannelNotFoundEntity:
                    await check.close()
                    await asyncio.sleep(0.05)
            for _ in range(3):
                await exchange.publish(
                    aio_pika.Message(
                        body=json.dumps(payload).encode(),
                        content_type="application/json",
                        delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
                        message_id=payload["requestId"],
                    ),
                    routing_key="ai.usage.recorded",
                )
            poison = {"invalid": True, "requestId": payload["requestId"]}
            await exchange.publish(
                aio_pika.Message(body=json.dumps(poison).encode()), routing_key="ai.usage.recorded"
            )
            dlq = await channel.declare_queue("billing.usage.recorded.dlq", passive=True)
            async with asyncio.timeout(15):
                while True:
                    async with settlement.database.sessions() as session:
                        row = await session.get(UsageEvent, UUID(payload["requestId"]))
                    if row and row.applied_at:
                        break
                    await asyncio.sleep(0.05)
                while True:
                    dead = await dlq.get(timeout=10, fail=False)
                    if dead is None:
                        await asyncio.sleep(0.05)
                        continue
                    matched = json.loads(dead.body) == poison
                    await dead.ack()
                    if matched:
                        break
            assert await used(settlement, payload) == sum(payload["totals"].values())
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
