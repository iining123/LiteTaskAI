"""Path 1 of usage delivery (billing spec v1.1 3.2a): hand the event straight to billing over HTTP.

The outbox row is written first and stays the source of truth. This call only shortens the way:
when billing answers 200 the event is settled and durable on its side, so the outbox row is marked
delivered and the relay does not send it again. Any other answer leaves the row to the relay
(path 2), and billing deduplicates by requestId if both arrive.
"""

import asyncio
import logging
import time
from typing import Any

import httpx

from ai_orchestrator.core.config_models import ServiceConfig

log = logging.getLogger(__name__)

# Settlement takes a workspace lock and writes the ledger, so allow more than the admit timeout.
DIRECT_TIMEOUT_SECONDS = 3.0


class DirectUsageSender:
    def __init__(self, client: httpx.AsyncClient, service: ServiceConfig) -> None:
        self._client = client
        self._url = f"{service.base_url.rstrip('/')}/internal/v1/usage"

    async def send(self, payload: dict[str, Any], trace_id: str | None) -> tuple[str, dict[str, Any]]:
        """Return (outcome, detail); outcome is OK, REJECTED (billing refused the content) or ERROR.

        Never raises: a failure here only means path 2 delivers the event.
        """
        started = time.monotonic()
        status: int | None = None
        error: str | None = None
        outcome = "ERROR"
        try:
            async with asyncio.timeout(DIRECT_TIMEOUT_SECONDS):
                response = await self._client.post(
                    self._url, json=payload, timeout=DIRECT_TIMEOUT_SECONDS,
                    headers={"X-Trace-Id": trace_id or str(payload.get("requestId")),
                             "X-Request-Source": "ai-orchestrator"},
                )
            status = response.status_code
            if status == 200:
                outcome = "OK"
            elif status == 400:
                # Same content would also be dead-lettered by the consumer; the relay still sends it
                # so the DLQ keeps the evidence (billing spec 3.2).
                outcome, error = "REJECTED", "billing returned 400"
            else:
                error = f"HTTP {status}"
        except (httpx.HTTPError, TimeoutError) as exc:
            error = type(exc).__name__
        except Exception as exc:  # path 1 must never break the terminal step
            log.exception("Direct usage delivery failed unexpectedly")
            error = type(exc).__name__
        detail = {"httpStatus": status, "error": error}
        return outcome, {**detail, "latencyMs": int((time.monotonic() - started) * 1000)}
