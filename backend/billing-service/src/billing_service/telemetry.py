import asyncio
import json
import logging
import re
from collections.abc import Mapping
from datetime import UTC, datetime, timedelta
from typing import Any, Protocol
from uuid import UUID

log = logging.getLogger(__name__)
_OUTCOMES = {
    "OK",
    "DENY",
    "FAIL_OPEN",
    "CONTRACT_ERROR",
    "RETRY",
    "DUPLICATE",
    "REJECTED",
    "MISMATCH",
    "ERROR",
}
_PRIVATE_KEYS = {
    "authorization",
    "proxyauthorization",
    "cookie",
    "setcookie",
    "apikey",
    "password",
    "secret",
    "accesstoken",
    "refreshtoken",
    "token",
    "credential",
    "credentials",
    "prompt",
    "prompts",
    "message",
    "messages",
    "messagepreview",
    "userinput",
    "usermessage",
    "originalrequest",
    "inputtext",
    "rawprompt",
    "querytext",
    "question",
    "content",
    "headers",
    "input",
    "query",
}
_BEARER = re.compile(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+")
_KEY = re.compile(r"\b(?:sk-|glpat-)[A-Za-z0-9_-]+")
_URL_CREDENTIAL = re.compile(r"(\b[a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s]+:[^/@\s]+@")
_NAMED_CREDENTIAL = re.compile(
    r"(?i)\b(password|api[_-]?key|access[_-]?token|refresh[_-]?token|client[_-]?secret)\s*[=:]\s*[^\s,;&]+"
)


class EventsRepository(Protocol):
    async def insert(self, event: dict[str, Any]) -> None: ...

    async def purge_before(self, cutoff: datetime) -> None: ...


def _safe_text(value: str) -> str:
    value = _BEARER.sub("Bearer [REDACTED]", value)
    value = _KEY.sub("[REDACTED]", value)
    value = _URL_CREDENTIAL.sub(r"\1[REDACTED]@", value)
    value = _NAMED_CREDENTIAL.sub(r"\1=[REDACTED]", value)
    return value[:4000]


def redact(value: Any, depth: int = 0) -> Any:
    if depth > 12:
        return "[TRUNCATED]"
    if isinstance(value, Mapping):
        cleaned: dict[str, Any] = {}
        for key, item in list(value.items())[:200]:
            name = str(key)
            normalized = re.sub(r"[^a-z0-9]", "", name.lower())
            if normalized in _PRIVATE_KEYS or normalized.endswith(("password", "secret", "apikey")):
                cleaned[name] = "[REDACTED]"
            else:
                cleaned[name] = redact(item, depth + 1)
        return cleaned
    if isinstance(value, (list, tuple)):
        return [redact(item, depth + 1) for item in value[:200]]
    if isinstance(value, str):
        return _safe_text(value)
    if value is None or isinstance(value, (bool, int, float)):
        return value
    if isinstance(value, (datetime, UUID)):
        return str(value)
    return f"[{type(value).__name__}]"


def _log(level: int, payload: dict[str, Any]) -> None:
    log.log(level, json.dumps(payload, default=str, ensure_ascii=True))


class EventRecorder:
    def __init__(
        self, repository: EventsRepository, *, queue_size: int = 1000, close_timeout: float = 5.0
    ) -> None:
        self._repository = repository
        self._queue: asyncio.Queue[dict[str, Any]] = asyncio.Queue(maxsize=max(1, queue_size))
        self._worker: asyncio.Task[None] | None = None
        self._closed = False
        self._close_timeout = close_timeout
        self._stop = asyncio.Event()

    def record(
        self,
        point: str,
        outcome: str,
        trace_id: str,
        detail: dict[str, Any],
        request_id: UUID | None = None,
        reservation_id: str | None = None,
        workspace_id: UUID | None = None,
        user_id: UUID | None = None,
        latency_ms: int | None = None,
    ) -> None:
        try:
            event = {
                "occurred_at": datetime.now(UTC),
                "service": "billing-service",
                "point": _safe_text(point),
                "outcome": outcome,
                "trace_id": _safe_text(trace_id),
                "detail": redact(detail),
                "request_id": request_id,
                "reservation_id": _safe_text(reservation_id) if reservation_id else None,
                "workspace_id": workspace_id,
                "user_id": user_id,
                "latency_ms": latency_ms,
            }
            _log(logging.INFO, event)
            if outcome not in _OUTCOMES:
                _log(logging.WARNING, {"event": "telemetry.invalid_outcome"})
                return
            if self._closed:
                _log(logging.WARNING, {"event": "telemetry.recorder_closed"})
                return
            if self._worker is None or self._worker.done():
                loop = asyncio.get_running_loop()
                self._worker = loop.create_task(self._drain(), name="billing-event-writer")
            try:
                self._queue.put_nowait(event)
            except asyncio.QueueFull:
                _log(logging.WARNING, {"event": "telemetry.queue_full", "trace_id": event["trace_id"]})
        except Exception as error:
            _log(logging.WARNING, {"event": "telemetry.record_failed", "errorType": type(error).__name__})

    async def _drain(self) -> None:
        while True:
            event = await self._queue.get()
            try:
                await self._repository.insert(event)
            except Exception as error:
                _log(
                    logging.WARNING,
                    {
                        "event": "telemetry.write_failed",
                        "trace_id": event["trace_id"],
                        "errorType": type(error).__name__,
                    },
                )
            finally:
                self._queue.task_done()

    async def close(self) -> None:
        self._closed = True
        self._stop.set()
        if self._worker is None:
            return
        try:
            await asyncio.wait_for(self._queue.join(), timeout=self._close_timeout)
        except TimeoutError:
            _log(logging.WARNING, {"event": "telemetry.shutdown_timeout", "pending": self._queue.qsize()})
        finally:
            self._worker.cancel()
            try:
                await self._worker
            except asyncio.CancelledError:
                pass

    async def run_cleanup(self) -> None:
        while not self._closed:
            try:
                await self._repository.purge_before(datetime.now(UTC) - timedelta(days=90))
            except Exception as error:
                _log(
                    logging.WARNING, {"event": "telemetry.cleanup_failed", "errorType": type(error).__name__}
                )
            try:
                await asyncio.wait_for(self._stop.wait(), timeout=86400)
            except TimeoutError:
                continue
