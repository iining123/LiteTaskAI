from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from billing_service.container import build_container
from billing_service.policy.models import parse_policy
from billing_service.settings import Settings


@pytest.mark.parametrize(
    "active,pending,accepted",
    [("free", None, True), ("pro", "free", True), ("retired", None, False), ("pro", "retired", False)],
)
@pytest.mark.asyncio
async def test_container_checks_active_and_pending_subscription_references(
    tmp_path, active, pending, accepted
):
    settings = Settings(
        database_url="postgresql+asyncpg://billing:unused@127.0.0.1:5432/billing",
        redis_url="redis://127.0.0.1:6379/0",
        policy_source="file",
        policy_snapshot_path=tmp_path / "snapshot.json",
    )
    runtime = build_container(settings)
    policy = parse_policy((Path(__file__).parents[1] / "config" / "billing.yaml").read_text(encoding="utf-8"))
    runtime.subscriptions.repository.list_all = AsyncMock(
        return_value=[SimpleNamespace(plan_name=active, pending_plan_name=pending)]
    )
    try:
        validator = runtime.policies.validate_change
        assert validator is not None
        if accepted:
            await validator(None, policy)
        else:
            with pytest.raises(ValueError, match="active and pending"):
                await validator(None, policy)
        runtime.subscriptions.repository.list_all.assert_awaited_once_with()
    finally:
        await runtime.close()
