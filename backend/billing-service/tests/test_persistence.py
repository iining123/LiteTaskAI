import asyncio
import os
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

import pytest
import pytest_asyncio
from alembic import command
from alembic.config import Config
from sqlalchemy import func, inspect, select, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from billing_service.persistence.models import PolicyVersion, Subscription
from billing_service.persistence.repositories import (
    IntegrationEventsRepository,
    MemberCapsRepository,
    PolicyVersionsRepository,
    SubscriptionsRepository,
)
from billing_service.policy.models import parse_policy

pytestmark = [
    pytest.mark.asyncio,
    pytest.mark.skipif(
        not os.getenv("BILLING_TEST_DATABASE_URL"), reason="BILLING_TEST_DATABASE_URL is required"
    ),
]
ROOT = Path(__file__).resolve().parents[1]
QUOTAS = {"free": 200000, "pro": 2000000}


def migration_config(connection):
    config = Config(str(ROOT / "alembic.ini"))
    config.attributes["connection"] = connection
    return config


@pytest_asyncio.fixture
async def database():
    url = os.environ["BILLING_TEST_DATABASE_URL"].replace("postgresql://", "postgresql+asyncpg://", 1)
    schema = f"billing_test_{uuid4().hex}"
    maintenance = create_async_engine(url)
    engine = None
    async with maintenance.begin() as connection:
        await connection.execute(text(f'CREATE SCHEMA "{schema}"'))
    try:
        engine = create_async_engine(url, connect_args={"server_settings": {"search_path": schema}})
        async with engine.begin() as connection:
            await connection.run_sync(lambda sync: command.upgrade(migration_config(sync), "head"))
        sessions = async_sessionmaker(engine, expire_on_commit=False)
        yield SimpleNamespace(
            engine=engine,
            sessions=sessions,
            subscriptions=SubscriptionsRepository(sessions),
            caps=MemberCapsRepository(sessions),
            policies=PolicyVersionsRepository(sessions),
            events=IntegrationEventsRepository(sessions),
        )
    finally:
        if engine is not None:
            await engine.dispose()
        async with maintenance.begin() as connection:
            await connection.execute(text(f'DROP SCHEMA "{schema}" CASCADE'))
        await maintenance.dispose()


async def test_migration_roundtrip_and_four_owned_tables(database):
    async with database.engine.begin() as connection:
        tables = await connection.run_sync(lambda sync: set(inspect(sync).get_table_names()))
        assert {"subscriptions", "member_caps", "policy_versions", "integration_events"} <= tables
        revision = await connection.scalar(text("SELECT version_num FROM alembic_version"))
        assert {"reservations", "usage_events", "ledger_entries"} <= tables
        assert revision == "0004_expiry_reviews"
        await connection.run_sync(lambda sync: command.downgrade(migration_config(sync), "base"))
        tables = await connection.run_sync(lambda sync: set(inspect(sync).get_table_names()))
        assert tables == {"alembic_version"}
        await connection.run_sync(lambda sync: command.upgrade(migration_config(sync), "head"))
        revision = await connection.scalar(text("SELECT version_num FROM alembic_version"))
        assert revision == "0004_expiry_reviews"


async def test_concurrent_first_subscription_creation_keeps_one_row(database):
    workspace_id = uuid4()
    rows = await asyncio.gather(
        *(
            database.subscriptions.get_or_create(workspace_id, "free", 31, "Australia/Sydney")
            for _ in range(20)
        )
    )
    assert all(row.workspace_id == workspace_id and row.anchor_day == 31 for row in rows)
    async with database.sessions() as session:
        assert await session.scalar(select(func.count()).select_from(Subscription)) == 1
    row = await database.subscriptions.get_or_create(workspace_id, "pro", 1, "UTC")
    assert (row.plan_name, row.anchor_day, row.timezone) == ("free", 31, "Australia/Sydney")


async def test_incomplete_pending_plan_is_rejected_in_repository_and_database(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "pro", 15, "UTC")
    with pytest.raises(ValueError, match="provided together"):
        await database.subscriptions.update_plan(workspace_id, "pro", pending_plan_name="free")
    with pytest.raises(IntegrityError):
        async with database.sessions.begin() as session:
            row = await session.get(Subscription, workspace_id)
            row.pending_plan_name = "free"
            await session.flush()
    existing = await database.subscriptions.get(workspace_id)
    assert existing.pending_plan_name is None
    assert existing.pending_effective_at is None


async def test_upgrade_is_immediate_and_downgrade_waits_for_reset(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "free", 31, "Australia/Sydney")
    now = datetime(2027, 2, 15, tzinfo=UTC)
    upgraded = await database.subscriptions.change_plan(workspace_id, "pro", QUOTAS, now, "subscription_day")
    assert upgraded.plan_name == "pro"
    assert upgraded.anchor_day == 31
    assert upgraded.pending_plan_name is None
    pending = await database.subscriptions.change_plan(workspace_id, "free", QUOTAS, now, "subscription_day")
    assert pending.plan_name == "pro"
    assert pending.pending_plan_name == "free"
    boundary = datetime(2027, 2, 27, 13, tzinfo=UTC)
    assert pending.pending_effective_at == boundary
    before = await database.subscriptions.activate_due(workspace_id, boundary - timedelta(microseconds=1))
    assert before.plan_name == "pro"
    applied = await database.subscriptions.activate_due(workspace_id, boundary)
    assert applied.plan_name == "free"
    assert applied.anchor_day == 31
    assert applied.pending_plan_name is None
    assert applied.pending_effective_at is None


async def test_calendar_month_downgrade_preserves_subscription_anchor(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "pro", 15, "Australia/Sydney")
    pending = await database.subscriptions.change_plan(
        workspace_id, "free", QUOTAS, datetime(2026, 11, 14, 13, tzinfo=UTC), "calendar_month"
    )
    assert pending.pending_effective_at == datetime(2026, 11, 30, 13, tzinfo=UTC)
    assert pending.anchor_day == 15


async def test_selecting_current_plan_cancels_scheduled_downgrade(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "pro", 15, "UTC")
    now = datetime(2026, 11, 16, tzinfo=UTC)
    await database.subscriptions.change_plan(workspace_id, "free", QUOTAS, now, "subscription_day")
    kept = await database.subscriptions.change_plan(workspace_id, "pro", QUOTAS, now, "subscription_day")
    assert kept.plan_name == "pro"
    assert kept.pending_plan_name is None
    assert kept.pending_effective_at is None


async def test_due_plan_is_activated_before_comparing_new_change(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "pro", 15, "UTC")
    await database.subscriptions.change_plan(
        workspace_id, "free", QUOTAS, datetime(2026, 11, 16, tzinfo=UTC), "subscription_day"
    )
    changed = await database.subscriptions.change_plan(
        workspace_id, "free", QUOTAS, datetime(2026, 12, 15, tzinfo=UTC), "subscription_day"
    )
    assert changed.plan_name == "free"
    assert changed.pending_plan_name is None
    assert changed.pending_effective_at is None


async def test_activation_rechecks_row_after_waiting_for_lock(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "pro", 15, "UTC")
    now = datetime(2026, 11, 15, tzinfo=UTC)
    await database.subscriptions.update_plan(workspace_id, "pro", "free", now)
    started = asyncio.Event()

    async def activate():
        started.set()
        return await database.subscriptions.activate_due(workspace_id, now)

    async with database.sessions.begin() as session:
        row = await session.scalar(
            select(Subscription).where(Subscription.workspace_id == workspace_id).with_for_update()
        )
        task = asyncio.create_task(activate())
        await started.wait()
        await asyncio.sleep(0.03)
        assert not task.done()
        row.plan_name = "pro"
        row.pending_plan_name = None
        row.pending_effective_at = None
    result = await asyncio.wait_for(task, timeout=3)
    assert result.plan_name == "pro"
    assert result.pending_plan_name is None


async def test_simultaneous_plan_changes_never_downgrade_current_period(database):
    workspace_id = uuid4()
    await database.subscriptions.get_or_create(workspace_id, "free", 15, "UTC")
    now = datetime(2026, 11, 16, tzinfo=UTC)
    await asyncio.gather(
        database.subscriptions.change_plan(workspace_id, "pro", QUOTAS, now, "subscription_day"),
        database.subscriptions.change_plan(workspace_id, "free", QUOTAS, now, "subscription_day"),
    )
    result = await database.subscriptions.get(workspace_id)
    assert result.plan_name == "pro"
    assert result.anchor_day == 15
    assert result.pending_plan_name in (None, "free")


async def test_caps_keep_default_and_override_separate_and_remove_null(database):
    workspace_id, user_id = uuid4(), uuid4()
    await database.caps.set(workspace_id, None, 200000)
    await database.caps.set(workspace_id, user_id, 0)
    assert await database.caps.get(workspace_id, None) == 200000
    assert await database.caps.get(workspace_id, user_id) == 0
    assert await database.caps.overrides(workspace_id) == {user_id: 0}
    await database.caps.set(workspace_id, user_id, None)
    assert await database.caps.get(workspace_id, user_id) is None
    assert await database.caps.overrides(workspace_id) == {}
    assert await database.caps.get(workspace_id, None) == 200000


async def test_policy_version_reuse_is_idempotent_but_content_change_is_rejected(database):
    policy = parse_policy((ROOT / "config" / "billing.yaml").read_text(encoding="utf-8"))
    await asyncio.gather(database.policies.store(policy, "file"), database.policies.store(policy, "file"))
    changed = policy.model_copy(update={"default_plan": "pro"})
    with pytest.raises(ValueError, match="different content"):
        await database.policies.store(changed, "nacos")
    async with database.sessions() as session:
        stored = await session.get(PolicyVersion, policy.version)
        assert stored.document == policy.model_dump(mode="json")
        assert await session.scalar(select(func.count()).select_from(PolicyVersion)) == 1


async def test_events_filter_order_and_retention(database):
    request_id = uuid4()
    now = datetime.now(UTC)
    event = {
        "occurred_at": now,
        "service": "billing-service",
        "point": "billing.permission_check",
        "outcome": "DENY",
        "request_id": request_id,
        "trace_id": "trace-test",
        "detail": {"httpStatus": 403, "endpoint": "/test"},
    }
    await database.events.insert(event)
    await database.events.insert(event | {"occurred_at": now - timedelta(days=91)})
    await database.events.insert(event | {"request_id": uuid4(), "trace_id": "other"})
    rows = await database.events.query(request_id=request_id)
    assert len(rows) == 2
    assert rows[0]["occurred_at"] < rows[1]["occurred_at"]
    assert len(await database.events.query(trace_id="trace-test")) == 2
    await database.events.purge_before(now - timedelta(days=90))
    remaining = await database.events.query(request_id=request_id, trace_id="trace-test")
    assert len(remaining) == 1
    assert remaining[0]["occurred_at"] == now
