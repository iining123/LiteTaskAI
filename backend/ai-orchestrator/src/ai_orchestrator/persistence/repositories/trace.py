from datetime import datetime
from typing import Any, Literal
from uuid import UUID

from sqlalchemy import delete, func, insert, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import AiRequest, TraceStep, TraceVerdict

Verdict = Literal["CORRECT", "PARTIAL", "WRONG"]
VERDICTS: frozenset[str] = frozenset({"CORRECT", "PARTIAL", "WRONG"})


class TraceRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def start(
        self,
        *,
        request_id: UUID,
        parent_id: int | None,
        kind: str,
        name: str,
        round: int | None = None,
        agent_run_id: UUID | None = None,
        prompt_version: str | None = None,
        input: dict[str, Any] | None = None,
    ) -> int:
        """Insert a RUNNING step and return its id."""
        async with self._sessions() as session:
            async with session.begin():
                result = await session.execute(
                    insert(TraceStep)
                    .values(
                        request_id=request_id, parent_id=parent_id, kind=kind, name=name, round=round,
                        agent_run_id=agent_run_id, prompt_version=prompt_version, input=input, status="RUNNING",
                    )
                    .returning(TraceStep.id)
                )
                return result.scalar_one()

    async def finish(
        self,
        step_id: int,
        *,
        status: str,
        output: dict[str, Any] | None,
        error: str | None,
        model: str | None,
    ) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(TraceStep)
                    .where(TraceStep.id == step_id)
                    .values(status=status, output=output, error=error, model=model, finished_at=func.now())
                )

    async def mark(self, step_id: int, *, status: str, error: str) -> None:
        """Change the status of a finished step, e.g. a model output that a later check rejected."""
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(TraceStep).where(TraceStep.id == step_id).values(status=status, error=error)
                )

    async def list_for_request(self, request_id: UUID) -> list[TraceStep]:
        """In the order the steps started."""
        async with self._sessions() as session:
            result = await session.scalars(
                select(TraceStep).where(TraceStep.request_id == request_id).order_by(TraceStep.id)
            )
            return list(result)

    async def add_verdict(
        self,
        *,
        request_id: UUID,
        step_id: int | None,
        verdict: Verdict,
        reviewer: str,
        error_type: str | None = None,
        note: str | None = None,
    ) -> int:
        """Record an engineer's verdict on a whole request (step_id None) or on one of its steps."""
        if verdict not in VERDICTS:
            raise ValueError(f"verdict must be one of {sorted(VERDICTS)}: {verdict!r}")
        async with self._sessions() as session:
            async with session.begin():
                if step_id is not None:
                    owner = await session.scalar(select(TraceStep.request_id).where(TraceStep.id == step_id))
                    if owner != request_id:
                        raise ValueError(f"Trace step {step_id} does not belong to request {request_id}")
                inserted = await session.execute(
                    insert(TraceVerdict)
                    .values(
                        request_id=request_id, step_id=step_id, verdict=verdict,
                        error_type=error_type, note=note, reviewer=reviewer,
                    )
                    .returning(TraceVerdict.id)
                )
                return inserted.scalar_one()

    async def list_verdicts(self, request_id: UUID) -> list[TraceVerdict]:
        async with self._sessions() as session:
            result = await session.scalars(
                select(TraceVerdict).where(TraceVerdict.request_id == request_id).order_by(TraceVerdict.id)
            )
            return list(result)

    async def purge(self, *, started_before: datetime) -> int:
        """Delete the traces of requests started before the cutoff.

        Requests with verdicts keep their trace: it is the evidence behind an acceptance result.
        """
        async with self._sessions() as session:
            async with session.begin():
                deleted = await session.scalars(
                    delete(TraceStep)
                    .where(
                        TraceStep.request_id.in_(select(AiRequest.id).where(AiRequest.started_at < started_before)),
                        TraceStep.request_id.not_in(select(TraceVerdict.request_id)),
                    )
                    .returning(TraceStep.id)
                )
                return len(deleted.all())
