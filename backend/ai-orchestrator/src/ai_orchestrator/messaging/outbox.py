"""Outbox：事件与业务数据在同一事务里写入 outbox 表，后台任务再发到 RabbitMQ。

发送端用 SELECT ... FOR UPDATE SKIP LOCKED 取未发送的行，多副本同时运行也不会重复发送；
下游仍需按 message_id 幂等（Billing 按 requestId 去重）。

A row is marked sent only after the broker confirms it, or after billing has already accepted
the same event over HTTP (delivered_via = 'HTTP', billing spec v1.1 3.2a). A failed send is never
dropped.

Backoff belongs to the broker, not to the rows (v1.1 change C3). A publish fails because RabbitMQ
is down or nothing is bound to the route, never because of one row's content (bad content is
rejected by the consumer into the DLQ), so after a failure the relay waits 1, 2, 4 … seconds,
capped at 30 and with jitter, and then probes with the oldest row. Rows keep no timer of their
own: once one publish succeeds, every waiting row is due again immediately.
"""

import asyncio
import logging
import random
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.messaging.rabbitmq import RabbitPublisher
from ai_orchestrator.persistence.models import OutboxEvent
from ai_orchestrator.tracing.integration_events import IntegrationEvents

log = logging.getLogger(__name__)

BACKOFF_CAP_SECONDS = 30


def add_outbox_event(session: AsyncSession, event_type: str, message_id: str, payload: dict[str, Any]) -> None:
    session.add(OutboxEvent(event_type=event_type, message_id=message_id, payload=payload))


def backoff_seconds(failures: int) -> float:
    """1, 2, 4 … seconds after consecutive broker failures, capped at 30 seconds."""
    return float(min(2 ** max(failures - 1, 0), BACKOFF_CAP_SECONDS))


def with_jitter(seconds: float) -> float:
    """Spread replicas apart so they do not all probe a recovering broker at once."""
    return seconds * random.uniform(0.8, 1.2)


class OutboxRelay:
    BATCH_SIZE = 50
    POLL_INTERVAL_SECONDS = 1
    PUBLISH_TIMEOUT_SECONDS = 10

    def __init__(
        self,
        sessions: async_sessionmaker[AsyncSession],
        publisher: RabbitPublisher,
        integration_events: IntegrationEvents,
    ) -> None:
        self._sessions = sessions
        self._publisher = publisher
        self._integration = integration_events
        self.broker_failures = 0  # consecutive failed connects or publishes; 0 means the broker is up

    async def run_forever(self) -> None:
        while True:
            if not self._publisher.started:
                try:
                    await self._publisher.start()
                except Exception:
                    # RabbitMQ down at startup must not stop the service; events wait in the outbox.
                    self.broker_failures += 1
                    log.warning("RabbitMQ unavailable; outbox events are kept", exc_info=True)
                    await asyncio.sleep(self.next_delay())
                    continue
            sent = 0
            try:
                sent = await self.publish_batch()
            except Exception:
                log.exception("Outbox relay batch failed")
            # A full batch means a backlog (for example after an outage): keep going without pausing.
            if self.broker_failures == 0 and sent >= self.BATCH_SIZE:
                continue
            await asyncio.sleep(self.next_delay())

    def next_delay(self) -> float:
        if self.broker_failures == 0:
            return self.POLL_INTERVAL_SECONDS
        return with_jitter(backoff_seconds(self.broker_failures))

    async def publish_batch(self) -> int:
        """Send one batch of unsent events in order; returns how many were confirmed.

        The batch stops at the first failure: the broker is down or the route is unbound, so the
        remaining rows would fail the same way. The failed row stays first in line and is the
        next probe.
        """
        sent = 0
        async with self._sessions() as session, session.begin():
            rows = (await session.scalars(
                select(OutboxEvent)
                .where(OutboxEvent.published_at.is_(None))
                .order_by(OutboxEvent.id)
                .limit(self.BATCH_SIZE)
                .with_for_update(skip_locked=True)
            )).all()
            for row in rows:
                row.attempts += 1
                try:
                    await asyncio.wait_for(
                        self._publisher.publish(
                            row.event_type, row.message_id, row.payload, trace_id=row.trace_id,
                        ),
                        self.PUBLISH_TIMEOUT_SECONDS,
                    )
                except Exception as error:  # noqa: BLE001 - Any failure means not confirmed; retry later.
                    self.broker_failures += 1
                    self._record(row, "RETRY", error)
                    log.warning(
                        "Outbox event %s not sent (attempt %s); broker backoff %ss",
                        row.message_id, row.attempts, backoff_seconds(self.broker_failures),
                    )
                    break
                self.broker_failures = 0
                row.published_at = datetime.now(UTC)
                row.delivered_via = "MQ"
                self._record(row, "OK", None)
                sent += 1
        return sent

    def _record(self, row: OutboxEvent, outcome: str, error: Exception | None) -> None:
        payload = row.payload or {}
        self._integration.record(
            "orch.usage.published", outcome, trace_id=row.trace_id,
            request_id=_uuid(payload.get("requestId")), reservation_id=payload.get("reservationId"),
            workspace_id=_uuid(payload.get("workspaceId")), user_id=_uuid(payload.get("userId")),
            detail={"attempt": row.attempts, "error": type(error).__name__ if error else None},
        )


async def outbox_backlog(sessions: async_sessionmaker[AsyncSession]) -> dict[str, Any]:
    """Unsent events and the age of the oldest one, for the billing health check (v1.1 C5)."""
    async with sessions() as session:
        count, oldest = (await session.execute(
            select(func.count(), func.min(OutboxEvent.created_at)).where(OutboxEvent.published_at.is_(None))
        )).one()
    age = (datetime.now(UTC) - oldest).total_seconds() if oldest else None
    return {"pending": count, "oldestPendingSeconds": int(age) if age is not None else None}


def _uuid(value: Any) -> UUID | None:
    try:
        return UUID(value) if value else None
    except (TypeError, ValueError):
        return None
