import asyncio
import json
import logging
import time
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from sqlalchemy.exc import IntegrityError

from billing_service import redis_keys
from billing_service.errors import BillingError
from billing_service.quota.repository import ReservationsRepository
from billing_service.quota.scripts import QuotaScripts

log = logging.getLogger(__name__)


class QuotaService:
    def __init__(self, redis, subscriptions, balances, policies, events, repository: ReservationsRepository):
        self.redis = redis
        self.subscriptions = subscriptions
        self.balances = balances
        self.policies = policies
        self.events = events
        self.repository = repository
        self.scripts = QuotaScripts(redis, policies)
        # P3 installs a ledger-backed callback; never claim a charge without a durable ledger.
        self.confirm_handler: Callable[[Any, str], Awaitable[dict]] | None = None

    async def admit(self, body, trace_id):
        lock = self.redis.lock(
            self.scripts.prefix(body.workspaceId) + "op:" + str(body.requestId),
            timeout=60,
            blocking_timeout=1,
            sleep=0.01,
            thread_local=False,
        )
        acquired = False
        deadline_ms = int(time.time() * 1000) + 900
        try:
            async with asyncio.timeout(0.9):
                acquired = await lock.acquire()
                if not acquired:
                    raise BillingError(50301, "Admission is being processed. Please retry.")
                return await self._admit(body, trace_id, deadline_ms)
        except TimeoutError as error:
            raise BillingError(50301, "Admission deadline exceeded. Please retry.") from error
        finally:
            if acquired:
                from redis.exceptions import LockError

                try:
                    async with asyncio.timeout(0.04):
                        await lock.release()
                except (LockError, TimeoutError):
                    log.error("Admission lock release deferred to lease expiry")

    async def ensure_period(self, workspace_id, user_id, period_key=None):
        """Initialize quota/member counters for admission or P3's unreserved settlement.

        period is a local YYYY-MM-DD cycle start; omitted means the current cycle.
        Existing counters/settings are never overwritten. Historical Redis loss still
        requires P3 ledger recovery before calling this initializer.
        """
        ws, user, period = workspace_id, user_id, period_key
        subscription = await self.subscriptions.get_or_create_subscription(ws)
        now = (
            None
            if period is None
            else datetime.fromisoformat(period).replace(tzinfo=ZoneInfo(subscription.timezone))
        )
        resolved, _, _ = self.subscriptions.period(subscription, now)
        if period is not None and resolved != period:
            raise BillingError(40001, "period must be the start date of a billing cycle.")
        team = await self.redis.hmget(redis_keys.quota(ws, resolved), "limit", "used", "held")
        personal = await self.redis.hmget(redis_keys.member(ws, user, resolved), "cap", "used", "held")
        if all(value is not None for value in (*team, *personal)):
            return resolved
        async with self.balances._guard(ws):
            subscription = await self.subscriptions.get_or_create_subscription(ws)
            resolved, start, end = self.subscriptions.period(subscription, now)
            policy = self.policies.current
            default, overrides = await self.balances._caps(ws)
            cap, _ = self.balances._cap(user, default, overrides)
            previous = self.subscriptions.period(
                subscription, start.astimezone(UTC) - timedelta(microseconds=1)
            )[0]
            await self.scripts.init_period(
                ws,
                user,
                resolved,
                previous,
                self.subscriptions.limit(subscription),
                cap,
                int((end + timedelta(days=40)).timestamp()),
                policy.policy.overage_settlement == "carry_over",
            )
        return resolved

    async def _admit(self, body, trace_id, deadline_ms):
        ws, user = body.workspaceId, body.userId
        period = await self.ensure_period(ws, user)
        policy = self.policies.current
        ttl = policy.policy.reservation_ttl_seconds
        now = datetime.now(UTC)
        reservation = "r_" + uuid4().hex
        values = dict(
            id=reservation,
            request_id=str(body.requestId),
            workspace_id=str(ws),
            user_id=str(user),
            period_key=period,
            requested=body.requestedTokens,
            status="HELD",
            policy_version=policy.version,
            created_at=now.isoformat(),
            expires_at=(now + timedelta(seconds=ttl)).isoformat(),
        )
        try:
            result = await self.scripts.admit(
                ws,
                user,
                period,
                body.requestId,
                reservation,
                body.requestedTokens,
                policy.policy.min_admit_tokens,
                policy.version,
                ttl,
                json.dumps(values),
                body.model_dump(mode="json"),
                deadline_ms,
            )
            response = result["response"]
            rid = response["reservationId"]
            if rid:
                journal = await self.redis.hget(self.scripts.prefix(ws) + "pending", rid)
                if journal:
                    await self.repository.save(self._row(json.loads(journal)))
        except BaseException as error:
            try:
                async with asyncio.timeout(0.04):
                    await self.scripts.abort(ws, user, period, body.requestId, reservation)
            except Exception:
                log.exception("Admission compensation deferred to recovery journal")
            if isinstance(error, IntegrityError) and getattr(error.orig, "sqlstate", None) == "23505":
                raise BillingError(
                    40001,
                    "requestId conflicts with an existing reservation.",
                    {"fields": [{"path": "requestId", "problem": "already used"}]},
                ) from error
            raise
        self.events.record(
            "billing.admit",
            "DUPLICATE" if result["duplicate"] else ("OK" if response["decision"] == "ALLOW" else "DENY"),
            trace_id,
            dict(
                requestedTokens=body.requestedTokens,
                grantedTokens=result.get("granted", response.get("allowedTokens")),
                reasonCode=response["reasonCode"],
                periodKey=response["periodKey"],
                policyVersion=response["policyVersion"],
                teamAvailableBefore=result.get("teamAvailableBefore"),
                memberAvailableBefore=result.get("memberAvailableBefore"),
            ),
            request_id=body.requestId,
            workspace_id=ws,
            user_id=user,
            reservation_id=response["reservationId"],
        )
        return response

    @staticmethod
    def _row(values):
        row = dict(values)
        for key in ("request_id", "workspace_id", "user_id"):
            row[key] = UUID(row[key])
        for key in ("created_at", "expires_at"):
            row[key] = datetime.fromisoformat(row[key])
        return row

    async def extend(self, body, trace_id):
        row = await self.repository.get(body.reservationId)
        if row is None or row.status != "HELD" or row.expires_at <= datetime.now(UTC):
            raise BillingError(40401, "Reservation does not exist or has ended.")
        result = await self.scripts.extend(
            row.workspace_id,
            row.user_id,
            row.period_key,
            row.id,
            body.extendSeq,
            body.requestedTokens,
            self.policies.current.policy.min_admit_tokens,
        )
        held = await self.redis.hget(self.scripts.prefix(row.workspace_id) + "r:" + row.id, "held")
        if held is not None:
            await self.repository.granted(row.id, int(held))
        self.events.record(
            "billing.extend",
            "DUPLICATE"
            if result["duplicate"]
            else ("OK" if result["response"]["decision"] == "ALLOW" else "DENY"),
            trace_id,
            dict(
                extendSeq=body.extendSeq,
                requestedTokens=body.requestedTokens,
                grantedTokens=result["response"]["grantedTokens"],
                reasonCode=result["response"]["reasonCode"],
                periodKey=row.period_key,
                policyVersion=row.policy_version,
                teamAvailableBefore=result.get("teamAvailableBefore"),
                memberAvailableBefore=result.get("memberAvailableBefore"),
            ),
            request_id=row.request_id,
            workspace_id=row.workspace_id,
            user_id=row.user_id,
            reservation_id=row.id,
        )
        return result["response"]

    async def release(self, body, trace_id, expired=False):
        row = await self.repository.get(body.reservationId)
        if row is None:
            return
        result = await self.scripts.release(row.workspace_id, row.user_id, row.period_key, row.id)
        settled = await self.redis.exists(
            self.scripts.prefix(row.workspace_id) + "settled:" + str(row.request_id)
        )
        await self.repository.status(row.id, "SETTLED" if settled else ("EXPIRED" if expired else "RELEASED"))
        detail = dict(reason=body.reason, releasedTokens=result["releasedTokens"])
        if expired:
            detail.update(
                heldTokens=result["releasedTokens"],
                ageSeconds=int((datetime.now(UTC) - row.created_at).total_seconds()),
            )
        self.events.record(
            "billing.reservation_expired" if expired else "billing.release",
            "DUPLICATE" if result["duplicate"] else "OK",
            trace_id,
            detail,
            request_id=row.request_id,
            workspace_id=row.workspace_id,
            user_id=row.user_id,
            reservation_id=row.id,
        )

    async def confirm(self, body, trace_id):
        if body.capability not in self.policies.current.capabilities:
            raise BillingError(
                40001,
                "Capability is not configured.",
                {"fields": [{"path": "capability", "problem": "not configured"}]},
            )
        if self.confirm_handler is None:
            raise BillingError(50301, "Ledger confirmation requires the P3 ledger integration.")
        return await self.confirm_handler(body, trace_id)

    async def recover(self):
        # Journal is written atomically with a hold and never expires before recovery.
        async for key in self.redis.scan_iter(match="billing:{*}:pending", count=100):
            for rid, raw in (await self.redis.hgetall(key)).items():
                values = self._row(json.loads(raw))
                await self.repository.save(values)
                if values["expires_at"] <= datetime.now(UTC):
                    from billing_service.quota.models import Release

                    await self.release(
                        Release(reservationId=rid, reason="STALE_REQUEST"), "expiry-recovery", True
                    )
        # Catch interrupted status writes after release/settle removed the journal.
        for row in await self.repository.expired(datetime.now(UTC)):
            from billing_service.quota.models import Release

            await self.release(Release(reservationId=row.id, reason="STALE_REQUEST"), "expiry-recovery", True)

    async def run_expiry(self):
        while True:
            try:
                await self.recover()
            except Exception:
                log.exception("Reservation recovery failed")
            await asyncio.sleep(60)
