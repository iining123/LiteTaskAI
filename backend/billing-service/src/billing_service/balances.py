import asyncio
import logging
from contextlib import asynccontextmanager
from datetime import UTC, timedelta
from uuid import UUID

from redis.exceptions import LockError, WatchError

from billing_service import redis_keys
from billing_service.errors import BillingError

log = logging.getLogger(__name__)


def _counter(values: dict, name: str) -> int:
    try:
        value = int(values.get(name, 0))
    except (TypeError, ValueError) as exc:
        raise BillingError(50302, "Billing counters are invalid.") from exc
    if value < 0:
        raise BillingError(50302, "Billing counters are invalid.")
    return value


def _usage(values: dict, limit: int | None, source=None) -> dict:
    used, held = _counter(values, "used"), _counter(values, "held")
    return {
        "used": used,
        "held": held,
        "cap": limit,
        "capSource": source,
        "available": None if limit is None else limit - used - held,
    }


def _team(values: dict) -> tuple[int, int, int]:
    if any(field not in values for field in ("limit", "used", "held")):
        raise BillingError(50302, "Billing counters are incomplete.")
    return _counter(values, "limit"), _counter(values, "used"), _counter(values, "held")


class BalanceService:
    def __init__(self, redis, subscriptions, caps, policies, refresh_seconds=3):
        self.redis = redis
        self.subscriptions = subscriptions
        self.caps = caps
        self.policies = policies
        self.refresh_seconds = refresh_seconds

    @asynccontextmanager
    async def _guard(self, workspace_id):
        lock = self.redis.lock(
            f"billing:{{{workspace_id}}}:config-sync", timeout=60, blocking_timeout=5, thread_local=False
        )
        if not await lock.acquire():
            raise BillingError(50301, "Workspace billing settings are busy. Please retry.")
        try:
            async with asyncio.timeout(50):
                yield
        finally:
            try:
                await lock.release()
            except LockError:
                log.error("Billing settings lock was lost")

    async def _caps(self, workspace_id):
        return await self.caps.get(workspace_id, None), await self.caps.overrides(workspace_id)

    @staticmethod
    def _cap(user_id, default, overrides):
        if user_id in overrides:
            return overrides[user_id], "MEMBER"
        return default, "DEFAULT" if default is not None else None

    async def overview(self, workspace_id, user_id):
        subscription = await self.subscriptions.get_or_create_subscription(workspace_id)
        key, start, end = self.subscriptions.period(subscription)
        policy = self.policies.current
        team = await self.redis.hgetall(redis_keys.quota(workspace_id, key))
        if team:
            limit, used, held = _team(team)
        else:
            limit, used, held = self.subscriptions.limit(subscription), 0, 0
            if policy.policy.overage_settlement == "carry_over":
                previous = self.subscriptions.period(
                    subscription, start.astimezone(UTC) - timedelta(microseconds=1)
                )[0]
                old = await self.redis.hgetall(redis_keys.quota(workspace_id, previous))
                if old:
                    old_limit, old_used, _ = _team(old)
                    used = max(0, old_used - old_limit)
        default, overrides = await self._caps(workspace_id)
        cap, source = self._cap(user_id, default, overrides)
        personal = await self.redis.hgetall(redis_keys.member(workspace_id, user_id, key))
        return {
            "planName": subscription.plan_name,
            "unit": "token",
            "period": {
                "key": key,
                "start": start.isoformat(),
                "nextResetAt": end.isoformat(),
                "timezone": subscription.timezone,
            },
            "workspace": {"limit": limit, "used": used, "held": held, "available": limit - used - held},
            "me": _usage(personal, cap, source),
            "defaultMemberCap": default,
            "policyVersion": policy.version,
        }

    async def members(self, workspace_id):
        subscription = await self.subscriptions.get_or_create_subscription(workspace_id)
        period_key = self.subscriptions.period(subscription)[0]
        default, overrides = await self._caps(workspace_id)
        rows = {}
        async for key in self.redis.scan_iter(
            match=redis_keys.members_pattern(workspace_id, period_key), count=200
        ):
            user_id = UUID(key.split(":")[-2])
            values = await self.redis.hgetall(key)
            if _counter(values, "used") or _counter(values, "held") or user_id in overrides:
                cap, source = self._cap(user_id, default, overrides)
                rows[user_id] = {"userId": str(user_id), **_usage(values, cap, source)}
        for user_id, cap in overrides.items():
            rows.setdefault(user_id, {"userId": str(user_id), **_usage({}, cap, "MEMBER")})
        items = sorted(rows.values(), key=lambda item: (-item["used"], item["userId"]))[:500]
        return {"periodKey": period_key, "items": items}

    async def _set_cap(self, key, cap, expires_at):
        async with self.redis.pipeline(transaction=True) as pipe:
            pipe.hset(key, "cap", "" if cap is None else str(cap))
            pipe.expireat(key, expires_at)
            await pipe.execute()

    async def set_cap(self, workspace_id, user_id, cap):
        async with self._guard(workspace_id):
            return await self._set_cap_locked(workspace_id, user_id, cap)

    async def _set_cap_locked(self, workspace_id, user_id, cap):
        subscription = await self.subscriptions.get_or_create_subscription(workspace_id)
        period_key, _, end = self.subscriptions.period(subscription)
        await self.caps.set(workspace_id, user_id, cap)
        default, overrides = await self._caps(workspace_id)
        expiry = int((end + timedelta(days=40)).timestamp())
        if user_id is None:
            async for key in self.redis.scan_iter(
                match=redis_keys.members_pattern(workspace_id, period_key), count=200
            ):
                member_id = UUID(key.split(":")[-2])
                if member_id not in overrides:
                    await self._set_cap(key, cap, expiry)
            return {"cap": cap}
        resolved, source = self._cap(user_id, default, overrides)
        await self._set_cap(redis_keys.member(workspace_id, user_id, period_key), resolved, expiry)
        return {"userId": str(user_id), "cap": resolved, "capSource": source}

    async def refresh_workspace(self, workspace_id):
        async with self._guard(workspace_id):
            await self._refresh_workspace_locked(workspace_id)

    async def change_plan(self, workspace_id, plan_name):
        async with self._guard(workspace_id):
            subscription = await self.subscriptions.change_plan(workspace_id, plan_name)
            await self._refresh_workspace_locked(workspace_id)
            return subscription

    async def _refresh_workspace_locked(self, workspace_id):
        subscription = await self.subscriptions.get_or_create_subscription(workspace_id)
        key, _, end = self.subscriptions.period(subscription)
        quota_key = redis_keys.quota(workspace_id, key)
        for attempt in range(5):
            try:
                async with self.redis.pipeline(transaction=True) as pipe:
                    await pipe.watch(quota_key)
                    if not await pipe.exists(quota_key):
                        await pipe.unwatch()
                        break
                    pipe.multi()
                    pipe.hset(quota_key, "limit", self.subscriptions.limit(subscription))
                    await pipe.execute()
                    break
            except WatchError:
                if attempt == 4:
                    raise
        default, overrides = await self._caps(workspace_id)
        expiry = int((end + timedelta(days=40)).timestamp())
        async for member_key in self.redis.scan_iter(
            match=redis_keys.members_pattern(workspace_id, key), count=200
        ):
            user_id = UUID(member_key.split(":")[-2])
            cap, _ = self._cap(user_id, default, overrides)
            await self._set_cap(member_key, cap, expiry)

    async def refresh_all(self, old=None, new=None):
        first_error = None
        for subscription in await self.subscriptions.repository.list_all():
            try:
                await self.refresh_workspace(subscription.workspace_id)
            except Exception as error:
                if first_error is None:
                    first_error = error
                log.error(
                    "Workspace billing cache refresh failed workspace_id=%s type=%s",
                    subscription.workspace_id,
                    type(error).__name__,
                )
        if first_error is not None:
            raise first_error

    async def run_refresh(self):
        while True:
            try:
                await self.refresh_all()
            except Exception:
                log.error("Billing cache refresh failed", exc_info=False)
            await asyncio.sleep(self.refresh_seconds)
