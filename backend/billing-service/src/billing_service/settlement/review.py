"""Expiry review (billing spec v1.1 3.2b): an EXPIRED reservation is a suspected lost report.

A hold that reaches its TTL without settlement is released by P2 as before, so quota is never
locked. This job then asks the orchestrator what became of the request and settles from its answer:

  REPORTED + event -> settle it now (same idempotent process as MQ and HTTP)      -> RECOVERED
  usage already in the ledger (a late MQ or HTTP delivery got there first)        -> RESOLVED
  RUNNING          -> check again later; give up after MAX_AGE                     -> UNVERIFIABLE
  DISABLED         -> usage reporting is switched off on purpose                   -> RESOLVED
  404              -> the orchestrator has no such request                         -> UNVERIFIABLE
  unreachable/5xx  -> retry with backoff (1, 2, 4 … minutes, capped at an hour)

Reviews are discovered by scanning reservations rather than registered at expiry, so a crash
between release and registration cannot lose one. UNVERIFIABLE reviews are the alert signal.
"""

import asyncio
import logging
from datetime import UTC, datetime, timedelta
from uuid import UUID

import httpx
from pydantic import ValidationError
from sqlalchemy import BigInteger, CheckConstraint, DateTime, Index, Integer, Text, Uuid, func, select, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Mapped, mapped_column

from billing_service.errors import BillingError
from billing_service.persistence.models import Base
from billing_service.quota.repository import Reservation
from billing_service.settlement.repository import UsageEvent

log = logging.getLogger(__name__)

STATUSES = ("PENDING", "RECOVERED", "RESOLVED", "UNVERIFIABLE")


class ExpiryReview(Base):
    __tablename__ = "expiry_reviews"
    __table_args__ = (
        CheckConstraint(
            "status IN ('PENDING','RECOVERED','RESOLVED','UNVERIFIABLE')", name="ck_expiry_review_status"
        ),
        Index("ix_expiry_reviews_due", "status", "next_check_at"),
    )
    reservation_id: Mapped[str] = mapped_column(Text, primary_key=True)
    request_id: Mapped[UUID] = mapped_column(Uuid, unique=True, nullable=False)
    workspace_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    user_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    granted_tokens: Mapped[int] = mapped_column(BigInteger, nullable=False)
    expired_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    status: Mapped[str] = mapped_column(Text, nullable=False)
    attempts: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    next_check_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    result: Mapped[str | None] = mapped_column(Text)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    resolved_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class ExpiryReviewer:
    INTERVAL_SECONDS = 60
    BATCH_SIZE = 50
    LEASE = timedelta(minutes=5)  # a claimed review is invisible to other replicas this long
    RUNNING_RECHECK = timedelta(minutes=10)
    MAX_AGE = timedelta(hours=24)  # after this a still-running or unreachable request is reported
    LOOKBACK = timedelta(days=7)  # older expired reservations are not discovered
    TIMEOUT_SECONDS = 5.0

    def __init__(
        self, sessions, settlements, http: httpx.AsyncClient, orchestrator_url: str, events, clock=None
    ):
        self.sessions = sessions
        self.settlements = settlements
        self.http = http
        self.url = orchestrator_url.rstrip("/") + "/internal/v1/usage-events/"
        self.events = events
        self.clock = clock or (lambda: datetime.now(UTC))

    async def discover(self):
        """Open a review for every recently expired reservation that has no usage yet."""
        now = self.clock()
        settled = select(UsageEvent.request_id).where(UsageEvent.request_id == Reservation.request_id)
        source = select(
            Reservation.id,
            Reservation.request_id,
            Reservation.workspace_id,
            Reservation.user_id,
            Reservation.granted,
            Reservation.expires_at,
        ).where(
            Reservation.status == "EXPIRED",
            Reservation.expires_at >= now - self.LOOKBACK,
            ~settled.exists(),
        )
        async with self.sessions.begin() as session:
            rows = (await session.execute(source)).all()
            for row in rows:
                await session.execute(
                    insert(ExpiryReview)
                    .values(
                        reservation_id=row.id,
                        request_id=row.request_id,
                        workspace_id=row.workspace_id,
                        user_id=row.user_id,
                        granted_tokens=row.granted,
                        expired_at=row.expires_at,
                        status="PENDING",
                        attempts=0,
                        next_check_at=now,
                    )
                    .on_conflict_do_nothing()
                )
        return len(rows)

    async def claim(self):
        now = self.clock()
        async with self.sessions.begin() as session:
            due = (
                select(ExpiryReview.reservation_id)
                .where(ExpiryReview.status == "PENDING", ExpiryReview.next_check_at <= now)
                .order_by(ExpiryReview.next_check_at)
                .limit(self.BATCH_SIZE)
                .with_for_update(skip_locked=True)
            )
            return list(
                (
                    await session.scalars(
                        update(ExpiryReview)
                        .where(ExpiryReview.reservation_id.in_(due.scalar_subquery()))
                        .values(next_check_at=now + self.LEASE, attempts=ExpiryReview.attempts + 1)
                        .returning(ExpiryReview)
                    )
                ).all()
            )

    async def run_once(self):
        await self.discover()
        results = []
        for review in await self.claim():
            try:
                results.append(await self.check(review))
            except Exception:
                # The lease expires and another pass retries it.
                log.exception("Expiry review failed reservation_id=%s", review.reservation_id)
        return results

    async def run_forever(self):
        while True:
            try:
                await self.run_once()
            except Exception:
                log.exception("Expiry review pass failed")
            await asyncio.sleep(self.INTERVAL_SECONDS)

    async def check(self, review: ExpiryReview):
        trace_id = f"expiry-review-{review.reservation_id}"
        async with self.sessions() as session:
            if await session.get(UsageEvent, review.request_id) is not None:
                return await self._close(review, "RESOLVED", "ALREADY_SETTLED", trace_id)
        try:
            response = await self.http.get(
                self.url + str(review.request_id),
                headers={"X-Trace-Id": trace_id},
                timeout=self.TIMEOUT_SECONDS,
            )
        except (httpx.HTTPError, TimeoutError) as error:
            return await self._retry(review, type(error).__name__, trace_id)
        if response.status_code == 404:
            return await self._close(review, "UNVERIFIABLE", "UNKNOWN_TO_ORCHESTRATOR", trace_id)
        if response.status_code != 200:
            return await self._retry(review, f"HTTP {response.status_code}", trace_id)
        try:
            body = response.json()
            state, event = body["state"], body.get("event")
        except (ValueError, KeyError, TypeError):
            return await self._retry(review, "BAD_RESPONSE", trace_id)
        if state == "RUNNING":
            if self.clock() - review.expired_at >= self.MAX_AGE:
                return await self._close(review, "UNVERIFIABLE", "STILL_RUNNING", trace_id)
            return await self._later(review, self.RUNNING_RECHECK, "RUNNING", trace_id)
        if state == "DISABLED":
            return await self._close(review, "RESOLVED", "REPORTING_DISABLED", trace_id)
        if state != "REPORTED" or not isinstance(event, dict):
            return await self._retry(review, "BAD_RESPONSE", trace_id)
        if str(event.get("requestId")) != str(review.request_id):
            return await self._close(review, "UNVERIFIABLE", "IDENTITY_MISMATCH", trace_id)
        try:
            result = await self.settlements.process(event, trace_id, channel="REVIEW")
        except (ValidationError, ValueError):
            return await self._close(review, "UNVERIFIABLE", "INVALID_EVENT", trace_id)
        except BillingError as error:
            if error.code == 40001:
                return await self._close(review, "UNVERIFIABLE", "REJECTED", trace_id)
            return await self._retry(review, f"BILLING {error.code}", trace_id)
        return await self._close(
            review, "RECOVERED", "SETTLED_FROM_REVIEW", trace_id, ledgerEntryId=result["ledgerEntryId"]
        )

    async def _close(self, review, status, result, trace_id, **detail):
        async with self.sessions.begin() as session:
            await session.execute(
                update(ExpiryReview)
                .where(ExpiryReview.reservation_id == review.reservation_id)
                .values(status=status, result=result, resolved_at=self.clock())
            )
        outcome = {"RECOVERED": "OK", "RESOLVED": "DUPLICATE", "UNVERIFIABLE": "MISMATCH"}[status]
        self._record(review, outcome, trace_id, dict(status=status, result=result, **detail))
        if status == "UNVERIFIABLE":
            log.error(
                "billing_expiry_unverifiable reservation_id=%s request_id=%s result=%s",
                review.reservation_id,
                review.request_id,
                result,
            )
        return status, result

    async def _later(self, review, delay, result, trace_id):
        async with self.sessions.begin() as session:
            await session.execute(
                update(ExpiryReview)
                .where(ExpiryReview.reservation_id == review.reservation_id)
                .values(next_check_at=self.clock() + delay, result=result)
            )
        self._record(review, "RETRY", trace_id, dict(status="PENDING", result=result))
        return "PENDING", result

    async def _retry(self, review, error, trace_id):
        if self.clock() - review.expired_at >= self.MAX_AGE:
            return await self._close(
                review, "UNVERIFIABLE", "ORCHESTRATOR_UNREACHABLE", trace_id, error=error
            )
        delay = timedelta(minutes=min(2 ** max(review.attempts - 1, 0), 60))
        return await self._later(review, delay, error, trace_id)

    def _record(self, review, outcome, trace_id, detail):
        self.events.record(
            "billing.expiry_review",
            outcome,
            trace_id,
            dict(attempt=review.attempts, grantedTokens=review.granted_tokens, **detail),
            request_id=review.request_id,
            workspace_id=review.workspace_id,
            user_id=review.user_id,
            reservation_id=review.reservation_id,
        )
