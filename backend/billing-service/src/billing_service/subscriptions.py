from datetime import UTC, datetime
from uuid import UUID
from zoneinfo import ZoneInfo

from billing_service.errors import BillingError
from billing_service.periods import compute_period


class SubscriptionService:
    def __init__(self, repository, policies, clock=None):
        self.repository = repository
        self.policies = policies
        self.clock = clock or (lambda: datetime.now(UTC))

    def period(self, subscription, now=None):
        anchor = subscription.anchor_day
        if self.policies.current.policy.reset_anchor == "calendar_month":
            anchor = 1
        return compute_period(anchor, subscription.timezone, now or self.clock())

    async def get_or_create_subscription(self, workspace_id: UUID):
        policy = self.policies.current
        local_now = self.clock().astimezone(ZoneInfo(policy.timezone_default))
        await self.repository.get_or_create(
            workspace_id, policy.default_plan, local_now.day, policy.timezone_default
        )
        return await self.repository.activate_due(workspace_id, self.clock())

    def limit(self, subscription) -> int:
        plan = self.policies.current.plans.get(subscription.plan_name)
        if plan is None:
            raise BillingError(50302, "The workspace plan is not available in the current policy.")
        return plan["AI_REQUEST"].quota

    async def change_plan(self, workspace_id: UUID, plan_name: str):
        policy = self.policies.current
        if plan_name not in policy.plans:
            raise BillingError(
                40001,
                "Unknown plan.",
                {"fields": [{"path": "planName", "problem": "must reference an existing plan"}]},
            )
        await self.get_or_create_subscription(workspace_id)
        return await self.repository.change_plan(
            workspace_id,
            plan_name,
            {name: plan["AI_REQUEST"].quota for name, plan in policy.plans.items()},
            self.clock(),
            policy.policy.reset_anchor,
        )
