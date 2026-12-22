from typing import Any
from uuid import UUID

from sqlalchemy import func, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import AgentRun

INSTRUCTION_LIMIT = 8000  # characters kept for diagnostics


class AgentRunsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def start(
        self,
        *,
        agent_run_id: UUID,
        request_id: UUID,
        workspace_id: UUID,
        agent_id: str,
        prompt_version: str,
        instruction: str | None = None,
    ) -> None:
        """Persist a RUNNING record using the AgentTask.agent_run_id supplied by the caller.

        The instruction the agent received is kept in extra so a run can be traced after the fact.
        """
        async with self._sessions() as session:
            async with session.begin():
                session.add(
                    AgentRun(
                        id=agent_run_id,
                        request_id=request_id,
                        workspace_id=workspace_id,
                        agent_id=agent_id,
                        prompt_version=prompt_version,
                        status="RUNNING",
                        extra={"instruction": instruction[:INSTRUCTION_LIMIT]} if instruction else {},
                    )
                )
                await session.flush()

    async def finish(self, agent_run_id: UUID, *, status: str, output: dict[str, Any] | None) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(AgentRun)
                    .where(AgentRun.id == agent_run_id)
                    .values(status=status, output=output, finished_at=func.now())
                )

    async def list_for_request(self, request_id: UUID) -> list[AgentRun]:
        """Support reconnecting Agent cards and investigating failures."""
        async with self._sessions() as session:
            result = await session.scalars(
                select(AgentRun).where(AgentRun.request_id == request_id).order_by(AgentRun.started_at.asc())
            )
            return list(result)
