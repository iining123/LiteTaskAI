"""P4 integration points. P5 owns the integration_events table and migration."""

import json
import logging
from datetime import UTC, datetime
from typing import Any

from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.core.tasks import TaskSupervisor
from ai_orchestrator.core.tracing import current_trace_id

log = logging.getLogger(__name__)


class BillingEvents:
    def __init__(
        self,
        sessions: async_sessionmaker[AsyncSession] | None = None,
        tasks: TaskSupervisor | None = None,
    ) -> None:
        self.sessions = sessions
        self.tasks = tasks

    def emit(self, point: str, outcome: str, detail: dict[str, Any], **context: Any) -> None:
        record = {
            "occurred_at": datetime.now(UTC),
            "service": "ai-orchestrator", "point": point, "outcome": outcome,
            "trace_id": current_trace_id(), "request_id": None, "reservation_id": None,
            "workspace_id": None, "user_id": None, "latency_ms": None,
            **context, "detail": detail,
        }
        log.info(json.dumps(record, default=str, ensure_ascii=False))
        if self.sessions is not None and self.tasks is not None:
            self.tasks.spawn(self._write(record), name=f"integration-{point}")

    async def _write(self, record: dict[str, Any]) -> None:
        assert self.sessions is not None
        try:
            async with self.sessions() as session:
                # No ORM model here: the shared schema belongs to P5's migration 0004.
                await session.execute(text("""
                    INSERT INTO integration_events
                      (occurred_at, service, point, outcome, request_id, reservation_id,
                       workspace_id, user_id, trace_id, latency_ms, detail)
                    VALUES
                      (CAST(:occurred_at AS timestamptz), :service, :point, :outcome,
                       :request_id, :reservation_id, :workspace_id, :user_id,
                       :trace_id, :latency_ms, CAST(:detail AS jsonb))
                """), {**record, "detail": json.dumps(record["detail"], default=str)})
                await session.commit()
        except Exception:
            log.warning("Integration event write failed point=%s", record["point"], exc_info=True)
