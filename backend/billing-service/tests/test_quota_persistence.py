import os
from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from test_persistence import database  # noqa: F401
from test_quota import state  # noqa: F401

from billing_service.quota.repository import ReservationsRepository

pytestmark = [
    pytest.mark.asyncio,
    pytest.mark.skipif(
        not os.getenv("BILLING_TEST_DATABASE_URL"), reason="BILLING_TEST_DATABASE_URL required"
    ),
]


async def test_reservation_repository_roundtrip_and_recovery(database):  # noqa: F811
    repository = ReservationsRepository(database.sessions)
    rid = "r_" + uuid4().hex
    now = datetime.now(UTC)
    row = dict(
        id=rid,
        request_id=uuid4(),
        workspace_id=uuid4(),
        user_id=uuid4(),
        period_key="2026-11-15",
        requested=8000,
        granted=3000,
        status="HELD",
        policy_version="test",
        created_at=now,
        expires_at=now - timedelta(seconds=1),
    )
    await repository.save(row)
    await repository.save({**row, "granted": 4000})
    assert (await repository.get(rid)).granted == 4000
    assert rid in {r.id for r in await repository.expired(now)}
    await repository.granted(rid, 5000)
    assert (await repository.get(rid)).granted == 5000
    await repository.status(rid, "SETTLED")
    await repository.status(rid, "RELEASED")
    assert (await repository.get(rid)).status == "SETTLED"
    assert rid not in {r.id for r in await repository.expired(now)}


async def test_real_unique_conflict_releases_only_new_hold(database, state):  # noqa: F811
    from test_quota import body, counters

    from billing_service.errors import BillingError

    s = state
    s.quota.repository = ReservationsRepository(database.sessions)
    original = body(s)
    first = await s.quota.admit(original, "unique-test")
    # Lost/expired admission cache while SQL retains the globally unique request ID.
    prefix = s.quota.scripts.prefix(s.ws)
    await s.redis.delete(
        prefix + "req:" + str(original.requestId), prefix + "req-params:" + str(original.requestId)
    )
    with pytest.raises(BillingError) as error:
        await s.quota.admit(original, "unique-test")
    assert error.value.code == 40001
    assert (await counters(s))["held"] == 8000
    assert await s.redis.hlen(prefix + "pending") == 1
    assert await s.redis.exists(prefix + "r:" + first["reservationId"])
    assert (await s.quota.repository.get(first["reservationId"])).granted == 8000


@pytest.mark.parametrize("previous", ["RELEASED", "EXPIRED"])
async def test_p3_can_finalize_released_or_expired_reservation(database, previous):  # noqa: F811
    repository = ReservationsRepository(database.sessions)
    now = datetime.now(UTC)
    rid = "r_" + uuid4().hex
    await repository.save(
        dict(
            id=rid,
            request_id=uuid4(),
            workspace_id=uuid4(),
            user_id=uuid4(),
            period_key="2026-11-15",
            requested=1000,
            granted=1000,
            status=previous,
            policy_version="test",
            created_at=now,
            expires_at=now,
        )
    )
    await repository.status(rid, "SETTLED")
    assert (await repository.get(rid)).status == "SETTLED"
    await repository.status(rid, "EXPIRED")
    assert (await repository.get(rid)).status == "SETTLED"
