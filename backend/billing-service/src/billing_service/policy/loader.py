import asyncio
import logging
import os
import tempfile
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

from pydantic import ValidationError

from billing_service.policy.models import BillingPolicy, parse_policy
from billing_service.policy.sources import PolicySourceUnavailable

log = logging.getLogger(__name__)
PolicyCallback = Callable[[BillingPolicy | None, BillingPolicy], Awaitable[None]]


class PolicyLoadError(ValueError):
    def __init__(self, errors: list[dict[str, str]]):
        super().__init__("The billing policy could not be loaded")
        self.errors = errors


def _errors(exc: Exception) -> list[dict[str, str]]:
    if isinstance(exc, ValidationError):
        names = set(BillingPolicy.model_fields)
        return [
            {
                "path": str(error["loc"][0])
                if error["loc"] and error["loc"][0] in names
                else "policy",
                "problem": error["type"],
            }
            for error in exc.errors(include_input=False, include_context=False, include_url=False)
        ]
    return [{"path": "policy", "problem": type(exc).__name__}]


def _write_snapshot(path: Path, policy: BillingPolicy) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    descriptor, temporary = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as target:
            target.write(policy.model_dump_json(indent=2))
            target.flush()
            os.fsync(target.fileno())
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


class PolicyManager:
    def __init__(
        self,
        source: Any,
        snapshot_path: Path,
        versions: Any,
        events: Any,
        on_change: PolicyCallback | None = None,
        validate_change: PolicyCallback | None = None,
    ):
        self.source = source
        self.snapshot_path = Path(snapshot_path)
        self.versions = versions
        self.events = events
        self.on_change = on_change
        self.validate_change = validate_change
        self._current: BillingPolicy | None = None
        self._lock = asyncio.Lock()
        self._poller: asyncio.Task[None] | None = None
        self._closed = False
        self._starting = False
        self.poll_interval = 5.0
        self.last_sync_error: str | None = None

    @property
    def current(self) -> BillingPolicy:
        if self._current is None:
            raise RuntimeError("The billing policy has not been loaded")
        return self._current

    def _record(self, version: str | None, outcome: str, errors: list[dict[str, str]]) -> None:
        try:
            self.events.record(
                point="billing.policy_change",
                outcome=outcome,
                trace_id="policy",
                detail={"version": version, "source": self.source.name, "errors": errors},
            )
        except Exception as exc:
            log.warning("Policy event could not be recorded error_type=%s", type(exc).__name__)

    async def start(self) -> None:
        if self._closed:
            raise RuntimeError("The policy manager is closed")
        if self._current is not None:
            return
        self._starting = True
        try:
            try:
                await self.source.watch(self._on_source_change)
            except PolicySourceUnavailable as exc:
                log.warning("Policy listener unavailable error_type=%s", type(exc).__name__)
            async with self._lock:
                try:
                    content = await self.source.read()
                except PolicySourceUnavailable as exc:
                    if self.source.name != "nacos":
                        self._record(None, "REJECTED", _errors(exc))
                        raise PolicyLoadError(_errors(exc)) from exc
                    try:
                        content = await asyncio.to_thread(self.snapshot_path.read_text, encoding="utf-8")
                    except OSError as snapshot_exc:
                        self._record(None, "REJECTED", _errors(snapshot_exc))
                        raise PolicyLoadError(_errors(snapshot_exc)) from snapshot_exc
                    log.warning("Starting with the last validated policy snapshot")
                except Exception as exc:
                    self._record(None, "REJECTED", _errors(exc))
                    raise PolicyLoadError(_errors(exc)) from exc
                await self._apply(content)
        except BaseException:
            await self.source.close()
            raise
        finally:
            self._starting = False
        if self.source.name == "nacos":
            self._poller = asyncio.create_task(self._poll(), name="billing-policy-watch")

    async def reload(self) -> BillingPolicy:
        async with self._lock:
            if self._closed:
                raise RuntimeError("The policy manager is closed")
            try:
                content = await self.source.read()
            except PolicySourceUnavailable as exc:
                errors = _errors(exc)
                self._record(None, "REJECTED", errors)
                raise PolicyLoadError(errors) from exc
            except Exception as exc:
                errors = _errors(exc)
                self._record(None, "REJECTED", errors)
                raise PolicyLoadError(errors) from exc
            return await self._apply(content)

    async def _apply(self, content: str) -> BillingPolicy:
        candidate: BillingPolicy | None = None
        try:
            candidate = parse_policy(content)
            previous = self._current
            if previous is not None and previous.model_dump() == candidate.model_dump():
                return previous
            if previous is not None and set(previous.plans) - set(candidate.plans):
                raise ValueError("Live policy updates must retain existing plan definitions")
            if self.validate_change is not None:
                await self.validate_change(previous, candidate)
            await self.versions.store(candidate, self.source.name)
            await asyncio.to_thread(_write_snapshot, self.snapshot_path, candidate)
        except Exception as exc:
            errors = _errors(exc)
            self._record(candidate.version if candidate is not None else None, "REJECTED", errors)
            raise PolicyLoadError(errors) from exc
        self._current = candidate
        self.last_sync_error = None
        errors = []
        if self.on_change is not None:
            try:
                await self.on_change(previous, candidate)
            except Exception as exc:
                self.last_sync_error = type(exc).__name__
                errors = [{"path": "cache", "problem": "synchronization_pending"}]
                log.warning("Policy synchronization failed error_type=%s", self.last_sync_error)
        self._record(candidate.version, "OK", errors)
        return candidate

    async def _on_source_change(self) -> None:
        if self._closed or self._starting:
            return
        try:
            await self.reload()
        except PolicyLoadError:
            return

    async def _poll(self) -> None:
        while not self._closed:
            await asyncio.sleep(self.poll_interval)
            try:
                await self.source.watch(self._on_source_change)
            except PolicySourceUnavailable as exc:
                log.warning("Policy listener unavailable error_type=%s", type(exc).__name__)
            await self._on_source_change()

    async def close(self) -> None:
        self._closed = True
        if self._poller is not None:
            self._poller.cancel()
            await asyncio.gather(self._poller, return_exceptions=True)
            self._poller = None
        await self.source.close()
