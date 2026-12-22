import asyncio
import hashlib
import logging
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo

from sqlalchemy import select, text
from sqlalchemy.dialects.postgresql import insert

from billing_service import redis_keys
from billing_service.errors import BillingError
from billing_service.quota.repository import Reservation
from billing_service.settlement.models import (
    KNOWN_REASONS,
    UsageRecorded,
    payer_for,
    unknown_fields,
    weighted_tokens,
)
from billing_service.settlement.repository import LedgerEntry, UsageEvent, primary_entry

log = logging.getLogger(__name__)


class SettlementService:
    def __init__(self, sessions, quota, subscriptions, policies, events):
        self.sessions = sessions
        self.quota = quota
        self.subscriptions = subscriptions
        self.policies = policies
        self.events = events

    @asynccontextmanager
    async def workspace_lock(self, workspace_id):
        # A PostgreSQL transaction lock survives Redis loss and coordinates all P3 replicas.
        key = int.from_bytes(hashlib.sha256(str(workspace_id).encode()).digest()[:8], signed=True)
        async with self.sessions.begin() as session:
            await session.execute(text("SELECT pg_advisory_xact_lock(:key)"), {"key": key})
            yield

    async def process(self, payload, trace_id, channel="MQ"):
        """Settle one ai.usage.recorded event; MQ, HTTP and REVIEW deliveries share this (v1.1 3.2a)."""
        event = UsageRecorded.model_validate(payload)
        self.events.record(
            "billing.event_received",
            "OK",
            trace_id,
            dict(
                channel=channel,
                fields=[],
                unknownFields=unknown_fields(payload),
                schemaVersion=event.schemaVersion,
                unknownReason=event.terminationReason not in KNOWN_REASONS,
            ),
            request_id=event.requestId,
            workspace_id=event.workspaceId,
            user_id=event.userId,
        )
        async with self.workspace_lock(event.workspaceId):
            return await self._process(event, payload, trace_id)

    async def _process(self, event, payload, trace_id, confirm=False):
        async with self.sessions() as session:
            existing = await session.get(UsageEvent, event.requestId)
        if existing:
            if existing.payload != payload:
                raise BillingError(40001, "Request ID is already associated with different usage.")
            self.events.record(
                "billing.event_received",
                "DUPLICATE",
                trace_id,
                dict(fields=[], unknownFields=[], unknownReason=False, schemaVersion=1),
                request_id=event.requestId,
            )
            return await self._apply(event.requestId, trace_id)
        subscription = await self.subscriptions.get_or_create_subscription(event.workspaceId)
        reservation = await self.quota.repository.get(event.reservationId) if event.reservationId else None
        if reservation and (
            reservation.request_id != event.requestId
            or reservation.workspace_id != event.workspaceId
            or reservation.user_id != event.userId
        ):
            raise BillingError(40001, "Reservation identity does not match the usage event.")
        period = (
            reservation.period_key
            if reservation
            else self.subscriptions.period(subscription, event.startedAt)[0]
        )
        policy = self.policies.current
        kind, payer = ("CONFIRM", "CUSTOMER") if confirm else payer_for(event, policy)
        tokens = event.totals.output if confirm else weighted_tokens(event.totals, policy.weights)
        # Restore missing historical counters before the new ledger decision exists.
        await self._ensure(event.workspaceId, event.userId, period)
        async with self.sessions.begin() as session:
            added = await session.scalar(
                insert(UsageEvent)
                .values(
                    request_id=event.requestId,
                    payload=payload,
                )
                .on_conflict_do_nothing()
                .returning(UsageEvent.request_id)
            )
            if not added:
                raise BillingError(40001, "Request ID was concurrently used by another settlement.")
            session.add(
                LedgerEntry(
                    id=uuid4(),
                    request_id=event.requestId,
                    entry_type=kind,
                    workspace_id=event.workspaceId,
                    user_id=event.userId,
                    period_key=period,
                    capability=payload.get("capability", "AI_REQUEST"),
                    input_cache_hit=event.totals.inputCacheHit,
                    input_cache_miss=event.totals.inputCacheMiss,
                    output=event.totals.output,
                    reasoning=event.totals.reasoning,
                    billable_tokens=tokens,
                    payer=payer,
                    termination_reason=event.terminationReason,
                    policy_version=policy.version,
                    reservation_id=event.reservationId,
                    granted_tokens=reservation.granted if reservation else 0,
                    quota_limit=self.subscriptions.limit(subscription),
                )
            )
        return await self._apply(event.requestId, trace_id)

    async def _ensure(self, ws, user, period):
        team = await self.quota.redis.hmget(redis_keys.quota(ws, period), "limit", "used", "held")
        member = await self.quota.redis.hmget(redis_keys.member(ws, user, period), "used", "held")
        if any(value is None for value in (*team, *member)):
            await self._rebuild(ws, period, user, fix=True, only_missing=True)

    async def _apply(self, request_id, trace_id):
        async with self.sessions() as session:
            event = await session.get(UsageEvent, request_id)
            entry = await primary_entry(session, request_id)
        if event.applied_at:
            if entry.reservation_id:
                await self.quota.repository.status(entry.reservation_id, "SETTLED")
            return {"ledgerEntryId": str(entry.id)}
        await self._ensure(entry.workspace_id, entry.user_id, entry.period_key)
        subscription = await self.subscriptions.get_or_create_subscription(entry.workspace_id)
        current = self.subscriptions.period(subscription)[0]
        result = await self.quota.scripts.settle(
            entry.workspace_id,
            entry.user_id,
            entry.request_id,
            entry.period_key,
            entry.reservation_id,
            entry.billable_tokens,
            charge=entry.payer == "CUSTOMER",
            current_period_key=current,
        )
        async with self.sessions.begin() as session:
            row = await session.get(UsageEvent, request_id)
            row.applied_at = datetime.now(UTC)
            row.settlement_result = result
            if result["carriedTokens"]:
                values = {
                    column.name: getattr(entry, column.name)
                    for column in LedgerEntry.__table__.columns
                    if column.name != "created_at"
                }
                values.update(
                    id=uuid4(),
                    entry_type="OVERAGE_CARRY",
                    period_key=result["carryPeriodKey"],
                    billable_tokens=result["carriedTokens"],
                    input_cache_hit=0,
                    input_cache_miss=0,
                    output=0,
                    reasoning=0,
                )
                await session.execute(insert(LedgerEntry).values(**values).on_conflict_do_nothing())
        if entry.reservation_id:
            await self.quota.repository.status(entry.reservation_id, "SETTLED")
        ratio = entry.billable_tokens / entry.granted_tokens if entry.granted_tokens else None
        self.events.record(
            "billing.settled",
            "OK",
            trace_id,
            dict(
                entryType=entry.entry_type,
                payer=entry.payer,
                billableTokens=entry.billable_tokens,
                grantedTokens=entry.granted_tokens,
                overrunRatio=ratio,
                periodKey=entry.period_key,
            ),
            request_id=request_id,
        )
        if ratio is not None and ratio > 1.05:
            log.warning("billing_estimate_overrun request_id=%s ratio=%s", request_id, ratio)
        balance = await self.quota.redis.hmget(
            redis_keys.quota(entry.workspace_id, entry.period_key), "limit", "used", "held"
        )
        available = int(balance[0]) - int(balance[1]) - int(balance[2])
        if available < -self.policies.current.policy.max_overdraft_tokens:
            log.warning("billing_overdraft_exceeded request_id=%s available=%s", request_id, available)
            self.events.record(
                "billing.overdraft", "DENY", trace_id, dict(availableAfter=available), request_id=request_id
            )
        return {"ledgerEntryId": str(entry.id)}

    async def confirm(self, body, trace_id):
        # quantity is already expressed in the capability's billable unit.
        payload = body.model_dump(mode="json")
        async with self.workspace_lock(body.workspaceId):
            async with self.sessions() as session:
                stored = await session.get(UsageEvent, body.requestId)
            if stored:
                if stored.payload != payload:
                    raise BillingError(40001, "Request ID is already associated with different usage.")
                return await self._apply(body.requestId, trace_id)
            now = self.subscriptions.clock()
            event = UsageRecorded(
                schemaVersion=1,
                requestId=body.requestId,
                workspaceId=body.workspaceId,
                userId=body.userId,
                reservationId=body.reservationId,
                capability="AI_REQUEST",
                origin="AI",
                mode="DIRECT",
                status="SUCCEEDED",
                terminationReason="ANSWER_SAVED",
                startedAt=now,
                finishedAt=now,
                totals=dict(inputCacheHit=0, inputCacheMiss=0, output=body.quantity, reasoning=0),
                steps=[],
            )
            return await self._process(event, payload, trace_id, confirm=True)

    async def _rebuild(self, ws, period, user=None, fix=False, only_missing=False):
        """Compare-and-set repairs never overwrite a concurrent P2 Redis mutation."""
        from redis.exceptions import WatchError

        subscription = await self.subscriptions.get_or_create_subscription(ws)
        async with self.sessions() as session:
            candidates = list(
                (
                    await session.execute(
                        select(LedgerEntry, UsageEvent.applied_at)
                        .join(UsageEvent, UsageEvent.request_id == LedgerEntry.request_id)
                        .where(LedgerEntry.workspace_id == ws)
                    )
                ).all()
            )
            reservations = list(
                (
                    await session.scalars(
                        select(Reservation).where(
                            Reservation.workspace_id == ws,
                            Reservation.period_key == period,
                            Reservation.status == "HELD",
                        )
                    )
                ).all()
            )
        entries = []
        for entry, applied in candidates:
            marker = self.quota.scripts.prefix(ws) + "settled:" + str(entry.request_id)
            if applied is not None or await self.quota.redis.exists(marker):
                entries.append(entry)
        completed = {entry.request_id for entry in entries}
        reservations = [row for row in reservations if row.request_id not in completed]
        users = {row.user_id for row in entries if row.period_key == period}
        users.update(row.user_id for row in reservations)
        from uuid import UUID

        async for key in self.quota.redis.scan_iter(match=redis_keys.members_pattern(ws, period)):
            users.add(UUID(key.split(":m:", 1)[1].split(":", 1)[0]))
        if user:
            users.add(user)
        qkey = redis_keys.quota(ws, period)
        keys = [qkey, *(redis_keys.member(ws, item, period) for item in sorted(users))]
        pending = self.quota.scripts.prefix(ws) + "pending"
        default, overrides = await self.quota.balances._caps(ws)
        for attempt in range(5):
            async with self.quota.redis.pipeline(transaction=True) as pipe:
                try:
                    await pipe.watch(*keys, pending)
                    actual = {key: await pipe.hgetall(key) for key in keys}
                    journal = await pipe.hgetall(pending)
                    import json

                    holds = (
                        {} if actual[qkey] else {row.id: (row.user_id, row.granted) for row in reservations}
                    )
                    for rid, raw in journal.items():
                        data = json.loads(raw)
                        if data["period_key"] == period:
                            from uuid import UUID

                            holds[rid] = (UUID(data["user_id"]), data["granted"])
                    # Redis may have settled just before the durable applied marker.
                    for row in reservations:
                        marker = self.quota.scripts.prefix(ws) + "settled:" + str(row.request_id)
                        if await pipe.exists(marker):
                            holds.pop(row.id, None)
                    team_used = 0
                    periods = sorted(
                        {row.period_key for row in entries if row.period_key <= period} | {period}
                    )
                    cursor = periods[0]
                    complete_periods = []
                    while cursor <= period:
                        complete_periods.append(cursor)
                        local_start = datetime.fromisoformat(cursor).replace(
                            tzinfo=ZoneInfo(subscription.timezone)
                        )
                        _, _, boundary = self.subscriptions.period(subscription, local_start)
                        cursor = self.subscriptions.period(subscription, boundary)[0]
                    periods = complete_periods
                    for key in periods:
                        relevant = [
                            row
                            for row in entries
                            if row.period_key == key and row.entry_type != "OVERAGE_CARRY"
                        ]
                        amount = sum(row.billable_tokens for row in relevant if row.payer == "CUSTOMER")
                        team_used += amount
                        if key != period:
                            limit = (
                                relevant[0].quota_limit
                                if relevant
                                else self.subscriptions.limit(subscription)
                            )
                            team_used = (
                                max(0, team_used - limit)
                                if self.policies.current.policy.overage_settlement == "carry_over"
                                else 0
                            )
                    expected = {
                        qkey: dict(
                            limit=int(actual[qkey].get("limit", self.subscriptions.limit(subscription))),
                            used=team_used,
                            held=sum(value[1] for value in holds.values()),
                        )
                    }
                    for member in users:
                        cap, _ = self.quota.balances._cap(member, default, overrides)
                        expected[redis_keys.member(ws, member, period)] = dict(
                            cap=actual[redis_keys.member(ws, member, period)].get(
                                "cap", "" if cap is None else cap
                            ),
                            used=sum(
                                row.billable_tokens
                                for row in entries
                                if row.period_key == period
                                and row.user_id == member
                                and row.payer == "CUSTOMER"
                                and row.entry_type != "OVERAGE_CARRY"
                            ),
                            held=sum(amount for owner, amount in holds.values() if owner == member),
                        )
                    changes = {}
                    for key, values in expected.items():
                        fields = {
                            name: value
                            for name, value in values.items()
                            if (not only_missing or name not in actual[key])
                            and str(actual[key].get(name)) != str(value)
                        }
                        if fields:
                            changes[key] = fields
                    if fix and changes:
                        pipe.multi()
                        for key, values in changes.items():
                            pipe.hset(key, mapping=values)
                            pipe.expire(key, 3456000)
                        if not actual[qkey]:
                            # Restore the journal too, so P2 can release reconstructed holds exactly once.
                            for row in reservations:
                                if row.id not in holds:
                                    continue
                                values = {
                                    column.name: getattr(row, column.name)
                                    for column in Reservation.__table__.columns
                                }
                                pipe.hset(pending, row.id, json.dumps(values, default=str))
                        await pipe.execute()
                    if changes:
                        self.events.record(
                            "billing.reconcile",
                            "MISMATCH",
                            "reconciliation",
                            dict(periodKey=period, expected=expected, actual=actual, fixed=fix),
                            workspace_id=ws,
                        )
                    return changes
                except WatchError:
                    if attempt == 4:
                        raise

    async def reconcile(self, fix=False):
        changes = []
        for subscription in await self.subscriptions.repository.list_all():
            ws = subscription.workspace_id
            async with self.workspace_lock(ws):
                async with self.sessions() as session:
                    pending = list(
                        (
                            await session.scalars(
                                select(UsageEvent.request_id)
                                .join(LedgerEntry, LedgerEntry.request_id == UsageEvent.request_id)
                                .where(
                                    LedgerEntry.workspace_id == ws,
                                    UsageEvent.applied_at.is_(None),
                                    LedgerEntry.entry_type != "OVERAGE_CARRY",
                                )
                            )
                        ).all()
                    )
                for request in pending:
                    await self._apply(request, "reconcile-recovery")
                current = self.subscriptions.period(subscription)[0]
                changes.append(await self._rebuild(ws, current, fix=fix))
        return changes

    async def run_reconciliation(self, fix=False):
        while True:
            now = datetime.now(UTC)
            target = now.replace(hour=17, minute=0, second=0, microsecond=0)
            if target <= now:
                target += timedelta(days=1)
            await asyncio.sleep((target - now).total_seconds())
            try:
                await self.reconcile(fix)
            except Exception:
                log.exception("Billing reconciliation failed")

    async def platform_loss(self, start, end):
        async with self.sessions() as session:
            rows = (
                await session.execute(
                    select(LedgerEntry, UsageEvent.payload)
                    .join(UsageEvent, UsageEvent.request_id == LedgerEntry.request_id)
                    .where(LedgerEntry.payer == "PLATFORM")
                )
            ).all()
        totals = {}
        for entry, payload in rows:
            event = UsageRecorded.model_validate(payload)
            day = event.startedAt.astimezone(ZoneInfo("UTC")).date()
            if not start <= day <= end:
                continue
            for step in event.steps:
                if step.kind != "MODEL":
                    continue
                key = (day.isoformat(), event.terminationReason, step.model)
                totals[key] = totals.get(key, 0) + sum(step.tokens.model_dump().values())
        return {
            "items": [
                dict(date=day, terminationReason=reason, model=model, tokens=count)
                for (day, reason, model), count in sorted(totals.items(), key=lambda item: str(item[0]))
            ]
        }
