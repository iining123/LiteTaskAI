from uuid import UUID

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import UsageRecord


class UsageRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def add(self, record: UsageRecord) -> None:
        async with self._sessions() as session:
            async with session.begin():
                session.add(record)
                await session.flush()

    async def list_for_request(self, request_id: UUID) -> list[UsageRecord]:
        """Order by created_at ascending for billing aggregation."""
        async with self._sessions() as session:
            result = await session.scalars(
                select(UsageRecord)
                .where(UsageRecord.request_id == request_id)
                .order_by(UsageRecord.created_at.asc())
            )
            return list(result)
