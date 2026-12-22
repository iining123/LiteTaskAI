from dataclasses import dataclass, replace
from datetime import UTC, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import UUID, uuid4

import pytest

from billing_service.errors import BillingError
from billing_service.policy.models import parse_policy
from billing_service.subscriptions import SubscriptionService


@dataclass
class SubscriptionRecord:
    workspace_id: UUID
    plan_name: str
    anchor_day: int
    timezone: str
    pending_plan_name: str | None = None
    pending_effective_at: datetime | None = None


class MemorySubscriptions:
    def __init__(self):
        self.rows = {}
        self.activate_due = AsyncMock(side_effect=self._read)
        self.change_plan = AsyncMock()

    async def get_or_create(self, workspace_id, plan_name, anchor_day, timezone):
        self.rows.setdefault(workspace_id, SubscriptionRecord(workspace_id, plan_name, anchor_day, timezone))
        return replace(self.rows[workspace_id])

    async def _read(self, workspace_id, now):
        return replace(self.rows[workspace_id])


@pytest.fixture
def subscriptions():
    path = Path(__file__).resolve().parents[1] / "config" / "billing.yaml"
    policies = SimpleNamespace(current=parse_policy(path.read_text(encoding="utf-8")))
    clock = SimpleNamespace(now=datetime(2026, 11, 14, 13, 0, tzinfo=UTC))
    repository = MemorySubscriptions()
    service = SubscriptionService(repository, policies, clock=lambda: clock.now)
    return SimpleNamespace(service=service, repository=repository, clock=clock, policies=policies)


@pytest.mark.asyncio
async def test_first_subscription_uses_workspace_local_day(subscriptions):
    workspace_id = uuid4()
    row = await subscriptions.service.get_or_create_subscription(workspace_id)
    assert row.plan_name == "free"
    assert row.timezone == "Australia/Sydney"
    assert row.anchor_day == 15
    assert subscriptions.service.period(row)[0] == "2026-11-15"


@pytest.mark.asyncio
async def test_repeated_subscription_read_preserves_original_anchor(subscriptions):
    workspace_id = uuid4()
    original = await subscriptions.service.get_or_create_subscription(workspace_id)
    subscriptions.clock.now = datetime(2027, 1, 20, tzinfo=UTC)
    current = await subscriptions.service.get_or_create_subscription(workspace_id)
    assert current == original
    assert len(subscriptions.repository.rows) == 1


@pytest.mark.asyncio
async def test_plan_change_delegates_quotas_and_preserves_repository_result(subscriptions):
    workspace_id = uuid4()
    original = await subscriptions.service.get_or_create_subscription(workspace_id)
    subscriptions.clock.now = datetime(2026, 11, 20, tzinfo=UTC)
    expected = replace(original, plan_name="pro")
    subscriptions.repository.change_plan.return_value = expected
    changed = await subscriptions.service.change_plan(workspace_id, "pro")
    assert changed is expected
    assert subscriptions.service.limit(changed) == 2_000_000
    subscriptions.repository.change_plan.assert_awaited_once_with(
        workspace_id,
        "pro",
        {"free": 1_000_000, "pro": 2_000_000},
        subscriptions.clock.now,
        "subscription_day",
    )


@pytest.mark.asyncio
async def test_due_activation_uses_repository_recheck_and_current_clock(subscriptions):
    workspace_id = uuid4()
    original = await subscriptions.service.get_or_create_subscription(workspace_id)
    subscriptions.repository.rows[workspace_id] = replace(
        original,
        plan_name="pro",
        pending_plan_name="free",
        pending_effective_at=datetime(2026, 12, 14, 13, tzinfo=UTC),
    )
    subscriptions.clock.now = datetime(2026, 12, 14, 13, tzinfo=UTC)
    expected = replace(original, plan_name="free")
    subscriptions.repository.activate_due.side_effect = None
    subscriptions.repository.activate_due.return_value = expected
    subscriptions.repository.activate_due.reset_mock()
    after = await subscriptions.service.get_or_create_subscription(workspace_id)
    assert after is expected
    subscriptions.repository.activate_due.assert_awaited_once_with(workspace_id, subscriptions.clock.now)


@pytest.mark.asyncio
async def test_plan_change_passes_calendar_anchor_to_repository(subscriptions):
    workspace_id = uuid4()
    raw = subscriptions.policies.current.model_dump(mode="json")
    raw["policy"]["reset_anchor"] = "calendar_month"
    subscriptions.policies.current = type(subscriptions.policies.current).model_validate(raw)
    await subscriptions.service.change_plan(workspace_id, "free")
    subscriptions.repository.change_plan.assert_awaited_once_with(
        workspace_id,
        "free",
        {"free": 1_000_000, "pro": 2_000_000},
        subscriptions.clock.now,
        "calendar_month",
    )


@pytest.mark.asyncio
async def test_unknown_plan_does_not_create_subscription(subscriptions):
    with pytest.raises(BillingError) as caught:
        await subscriptions.service.change_plan(uuid4(), "missing")
    assert caught.value.code == 40001
    assert caught.value.data["fields"][0]["path"] == "planName"
    assert subscriptions.repository.rows == {}


@pytest.mark.asyncio
async def test_calendar_month_overrides_anchor_for_period_only(subscriptions):
    row = await subscriptions.service.get_or_create_subscription(uuid4())
    raw = subscriptions.policies.current.model_dump(mode="json")
    raw["policy"]["reset_anchor"] = "calendar_month"
    subscriptions.policies.current = type(subscriptions.policies.current).model_validate(raw)
    assert subscriptions.service.period(row)[0] == "2026-11-01"
    assert row.anchor_day == 15


@pytest.mark.asyncio
async def test_removed_active_plan_reports_configuration_failure(subscriptions):
    row = replace(await subscriptions.service.get_or_create_subscription(uuid4()), plan_name="pro")
    raw = subscriptions.policies.current.model_dump(mode="json")
    del raw["plans"]["pro"]
    subscriptions.policies.current = type(subscriptions.policies.current).model_validate(raw)
    with pytest.raises(BillingError) as caught:
        subscriptions.service.limit(row)
    assert caught.value.code == 50302
