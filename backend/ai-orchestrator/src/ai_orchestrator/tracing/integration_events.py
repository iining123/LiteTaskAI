"""Integration events: what actually happened on each line between the orchestrator and billing.

Billing spec section 5. The table has the same shape as billing's, so one request can be followed
across both services by requestId or traceId. Recording never affects the request: record() only
logs a JSON line and queues the row, and a background writer stores it; a failed write is logged
and dropped, never retried or raised.
"""

import asyncio
import json
import logging
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

from sqlalchemy import delete, or_, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import IntegrationEvent

log = logging.getLogger(__name__)

SERVICE = "ai-orchestrator"
OUTCOMES = frozenset({
    "OK", "DENY", "FAIL_OPEN", "CONTRACT_ERROR", "RETRY", "DUPLICATE", "REJECTED", "MISMATCH", "ERROR",
})
RETENTION_DAYS = 90
QUEUE_SIZE = 1000


class IntegrationEvents:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions
        self._queue: asyncio.Queue[IntegrationEvent] = asyncio.Queue(QUEUE_SIZE)

    def record(
        self,
        point: str,
        outcome: str,
        *,
        trace_id: str | None,
        detail: dict[str, Any],
        request_id: UUID | None = None,
        reservation_id: str | None = None,
        workspace_id: UUID | None = None,
        user_id: UUID | None = None,
        latency_ms: int | None = None,
    ) -> None:
        """Log the event and queue it for the database; never raises and never waits."""
        try:
            if outcome not in OUTCOMES:
                raise ValueError(f"unknown outcome {outcome!r}")
            event = IntegrationEvent(
                occurred_at=datetime.now(UTC), service=SERVICE, point=point, outcome=outcome,
                request_id=request_id, reservation_id=reservation_id, workspace_id=workspace_id,
                user_id=user_id, trace_id=trace_id or "", latency_ms=latency_ms, detail=detail,
            )
            log.info(json.dumps({"integrationEvent": _as_dict(event)}, default=str, ensure_ascii=False))
            self._queue.put_nowait(event)
        except asyncio.QueueFull:
            log.warning("Integration event queue full; %s kept in the log only", point)
        except Exception:
            log.exception("Integration event %s could not be recorded", point)

    async def run_writer(self) -> None:
        """Store queued events until cancelled; started with the service."""
        while True:
            event = await self._queue.get()
            await self._write(event)

    async def drain(self) -> None:
        """Store everything queued now; used at shutdown and in tests."""
        while not self._queue.empty():
            await self._write(self._queue.get_nowait())

    async def _write(self, event: IntegrationEvent) -> None:
        try:
            async with self._sessions() as session, session.begin():
                session.add(event)
        except Exception:
            log.warning("Integration event %s was not stored", event.point, exc_info=True)

    async def query(self, *, request_id: UUID | None = None, trace_id: str | None = None) -> list[dict[str, Any]]:
        conditions = []
        if request_id is not None:
            conditions.append(IntegrationEvent.request_id == request_id)
        if trace_id:
            conditions.append(IntegrationEvent.trace_id == trace_id)
        if not conditions:
            return []
        async with self._sessions() as session:
            rows = await session.scalars(
                select(IntegrationEvent).where(or_(*conditions))
                .order_by(IntegrationEvent.occurred_at, IntegrationEvent.id)
            )
            return [_as_dict(row) for row in rows]

    async def run_cleanup_loop(self) -> None:
        """Delete events older than the retention period once a day."""
        while True:
            try:
                async with self._sessions() as session, session.begin():
                    await session.execute(
                        delete(IntegrationEvent).where(
                            IntegrationEvent.occurred_at < datetime.now(UTC) - timedelta(days=RETENTION_DAYS)
                        )
                    )
            except Exception:
                log.warning("Integration event cleanup failed", exc_info=True)
            await asyncio.sleep(86400)


def _as_dict(event: IntegrationEvent) -> dict[str, Any]:
    """Database column names, as the debug endpoint and trace_request.sh return them."""
    return {
        "id": event.id,
        "occurred_at": event.occurred_at.isoformat(),
        "service": event.service,
        "point": event.point,
        "outcome": event.outcome,
        "request_id": str(event.request_id) if event.request_id else None,
        "reservation_id": event.reservation_id,
        "workspace_id": str(event.workspace_id) if event.workspace_id else None,
        "user_id": str(event.user_id) if event.user_id else None,
        "trace_id": event.trace_id,
        "latency_ms": event.latency_ms,
        "detail": event.detail,
    }
