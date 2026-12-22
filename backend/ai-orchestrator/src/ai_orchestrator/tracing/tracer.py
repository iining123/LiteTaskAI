"""Record the steps a request actually takes, each under the step that caused it.

Agents choose their own path, so there is no fixed list of steps to fill in. Each step records
itself instead: a row when it starts, its output and status when it ends. The parent is whatever
step is running in the current asyncio context, so agents dispatched in parallel each hang under
the planner round that sent them without anyone passing ids around.

Leaf steps (model and tool calls) pass nest=False: nothing runs under them, and the model stream
is an async generator, where setting the context would leak into the consumer.

Tracing is for diagnosis, so a failed trace write is logged and never fails the request.
Usage, by contrast, is billing data and its writes do propagate (see UsageRecorder).
"""

import asyncio
import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from contextvars import ContextVar, Token
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

from ai_orchestrator.persistence.repositories.trace import TraceRepository

log = logging.getLogger(__name__)

# Model outputs are stored whole up to this length; tool data is already capped by its response mapping.
TEXT_LIMIT = 20000

_parent: ContextVar[int | None] = ContextVar("trace_parent", default=None)


def clip(text: str | None, limit: int = TEXT_LIMIT) -> str | None:
    if text is None or len(text) <= limit:
        return text
    return text[:limit] + f"... [{len(text) - limit} more characters]"


@dataclass
class Step:
    """A running step. Set output (and model, status) before it ends; id is None when tracing is off."""

    id: int | None
    output: dict[str, Any] | None = None
    model: str | None = None
    status: str | None = None  # None ends as SUCCEEDED
    error: str | None = None
    _token: Token[int | None] | None = field(default=None, repr=False)


class Tracer:
    def __init__(self, repository: TraceRepository | None) -> None:
        self._repo = repository

    @classmethod
    def off(cls) -> "Tracer":
        """Records nothing; for tests and tools that do not look at traces."""
        return cls(None)

    async def begin(
        self,
        request_id: UUID,
        kind: str,
        name: str,
        *,
        nest: bool = True,
        round: int | None = None,
        agent_run_id: UUID | None = None,
        prompt_version: str | None = None,
        input: dict[str, Any] | None = None,
    ) -> Step:
        """Start a step; with nest, steps begun later in this context become its children until end()."""
        if self._repo is None:
            return Step(None)
        try:
            step_id = await self._repo.start(
                request_id=request_id, parent_id=_parent.get(), kind=kind, name=name, round=round,
                agent_run_id=agent_run_id, prompt_version=prompt_version, input=input,
            )
        except Exception:
            log.exception("Trace step not recorded request_id=%s kind=%s name=%s", request_id, kind, name)
            return Step(None)
        step = Step(step_id)
        if nest:
            step._token = _parent.set(step_id)
        return step

    async def end(self, step: Step, *, status: str | None = None, error: str | None = None) -> None:
        if step._token is not None:
            _parent.reset(step._token)
            step._token = None
        if self._repo is None or step.id is None:
            return
        try:
            await self._repo.finish(
                step.id, status=status or step.status or "SUCCEEDED", output=step.output,
                error=clip(error or step.error), model=step.model,
            )
        except Exception:
            log.exception("Trace step not finished step_id=%s", step.id)

    @asynccontextmanager
    async def step(
        self,
        request_id: UUID,
        kind: str,
        name: str,
        *,
        nest: bool = True,
        round: int | None = None,
        agent_run_id: UUID | None = None,
        prompt_version: str | None = None,
        input: dict[str, Any] | None = None,
    ) -> AsyncIterator[Step]:
        """begin() and end() around a block; an exception ends the step FAILED (CANCELLED) and is re-raised."""
        step = await self.begin(
            request_id, kind, name, nest=nest, round=round,
            agent_run_id=agent_run_id, prompt_version=prompt_version, input=input,
        )
        try:
            yield step
        except (asyncio.CancelledError, GeneratorExit):
            await self.end(step, status="CANCELLED")
            raise
        except BaseException as exc:
            await self.end(step, status="FAILED", error=describe(exc))
            raise
        else:
            await self.end(step)

    async def run_purge_loop(self, retention_days: int, interval_seconds: int = 3600) -> None:
        """Background job: delete traces past the retention period (they hold copies of business data)."""
        while True:
            try:
                await self.purge(retention_days)
            except Exception:
                log.exception("Trace purge failed")
            await asyncio.sleep(interval_seconds)

    async def purge(self, retention_days: int) -> int:
        if self._repo is None:
            return 0
        return await self._repo.purge(started_before=datetime.now(UTC) - timedelta(days=retention_days))

    async def reject(self, step_id: int | None, reason: str) -> None:
        """Mark a finished model call whose output a check rejected, so format failures can be counted."""
        if self._repo is None or step_id is None:
            return
        try:
            await self._repo.mark(step_id, status="REJECTED", error=clip(reason) or "")
        except Exception:
            log.exception("Trace rejection not recorded step_id=%s", step_id)


def describe(exc: BaseException) -> str:
    return f"{type(exc).__name__}: {getattr(exc, 'message', None) or exc}"
