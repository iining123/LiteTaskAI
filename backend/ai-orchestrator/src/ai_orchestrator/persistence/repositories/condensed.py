"""Condensed versions of over-long messages (memory spec 4.3 and 7.7). The original stays in messages."""

from collections.abc import Iterable
from dataclasses import dataclass
from typing import Any
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import CondensedMessage


@dataclass(frozen=True)
class Condensed:
    content: str
    tokens: int
    segments: int


class CondensedRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get_many(self, scope: Any, message_ids: Iterable[UUID]) -> dict[UUID, Condensed]:
        """The condensed versions that exist for these messages; rows of another owner are left out."""
        ids = list(message_ids)
        if not ids:
            return {}
        async with self._sessions() as session:
            rows = await session.scalars(
                select(CondensedMessage).where(
                    CondensedMessage.message_id.in_(ids),
                    CondensedMessage.conversation_id == scope.conversation_id,
                    CondensedMessage.user_id == scope.user_id,
                    CondensedMessage.workspace_id == scope.workspace_id,
                    CondensedMessage.project_id == scope.project_id,
                )
            )
            return {row.message_id: Condensed(row.content, row.tokens, row.segments) for row in rows}

    async def save(self, scope: Any, message_id: UUID, condensed: Condensed) -> None:
        """First writer wins: a condensed version is never replaced."""
        async with self._sessions() as session, session.begin():
            await session.execute(
                insert(CondensedMessage)
                .values(
                    message_id=message_id, conversation_id=scope.conversation_id, user_id=scope.user_id,
                    workspace_id=scope.workspace_id, project_id=scope.project_id,
                    content=condensed.content, tokens=condensed.tokens, segments=condensed.segments,
                )
                .on_conflict_do_nothing(index_elements=["message_id"])
            )
