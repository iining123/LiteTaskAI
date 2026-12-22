from datetime import UTC, date, datetime, timedelta

from fastapi import APIRouter, Depends, Query, Request
from pydantic import ValidationError
from sqlalchemy import func, select

from billing_service.errors import BillingError
from billing_service.quota.api import internal
from billing_service.quota.repository import Reservation
from billing_service.settlement.repository import UsageEvent
from billing_service.settlement.review import ExpiryReview

router = APIRouter()


@router.get("/internal/v1/reports/platform-loss")
async def platform_loss(request: Request, start: date = Query(), end: date = Query()):
    if end < start:
        raise BillingError(40001, "end must not precede start")
    return await request.app.state.container.settlements.platform_loss(start, end)


@router.post("/internal/v1/usage", dependencies=[Depends(internal)])
async def usage(request: Request):
    """Path 1 of usage delivery (v1.1 3.2a): the same ai.usage.recorded body as the MQ message.

    200 means the event is in the ledger and applied (or was already); a repeat returns the same
    ledgerEntryId. 400/40001 means the content is invalid or conflicts with a stored event.
    """
    try:
        payload = await request.json()
    except ValueError as error:
        raise BillingError(
            40001, "Request validation failed.", {"fields": [{"path": "body", "problem": "invalid JSON"}]}
        ) from error
    if not isinstance(payload, dict):
        raise BillingError(
            40001,
            "Request validation failed.",
            {"fields": [{"path": "body", "problem": "must be an object"}]},
        )
    try:
        return await request.app.state.container.settlements.process(
            payload, request.state.trace_id, channel="HTTP"
        )
    except ValidationError as error:
        fields = [
            {"path": ".".join(map(str, item["loc"])), "problem": item["msg"]} for item in error.errors()
        ]
        raise BillingError(40001, "Request validation failed.", {"fields": fields}) from error


@router.get("/internal/v1/health/settlement")
async def settlement_health(request: Request):
    """Counters behind the billing alerts (v1.1 5.4); read by scripts/check_billing_health.sh."""
    container = request.app.state.container
    now = datetime.now(UTC)
    day = now - timedelta(hours=24)
    async with container.settlements.sessions() as session:

        async def count(statement):
            return await session.scalar(select(func.count()).select_from(statement.subquery()))

        reviews = {
            status: await count(select(ExpiryReview.reservation_id).where(ExpiryReview.status == status))
            for status in ("PENDING", "UNVERIFIABLE")
        }
        result = {
            "expiredLast24h": await count(
                select(Reservation.id).where(Reservation.status == "EXPIRED", Reservation.expires_at >= day)
            ),
            "reviewsPending": reviews["PENDING"],
            "reviewsOverdue": await count(
                select(ExpiryReview.reservation_id).where(
                    ExpiryReview.status == "PENDING", ExpiryReview.created_at < now - timedelta(hours=1)
                )
            ),
            "recoveredLast24h": await count(
                select(ExpiryReview.reservation_id).where(
                    ExpiryReview.status == "RECOVERED", ExpiryReview.resolved_at >= day
                )
            ),
            "unverifiable": reviews["UNVERIFIABLE"],
            "unappliedEvents": await count(
                select(UsageEvent.request_id).where(
                    UsageEvent.applied_at.is_(None), UsageEvent.created_at < now - timedelta(minutes=5)
                )
            ),
        }
    consumer = container.consumer
    result["deadLetters"] = await consumer.dead_letter_count() if consumer is not None else None
    return result
