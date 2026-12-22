"""Conversation notes (memory spec 4.1). One row per conversation; version guards concurrent updates.

version 0 is a row that holds no notes yet: it exists only because an update failed before the
first success, to count the failures. get() still returns it; callers treat its notes as absent.
"""

import logging
from dataclasses import dataclass
from datetime import datetime
from typing import Any
from uuid import UUID

from sqlalchemy import func, select, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import ConversationMemory

log = logging.getLogger(__name__)

ERROR_LIMIT = 2000


@dataclass(frozen=True)
class Cursor:
    """The last message folded into the notes; messages are ordered by (created_at, id)."""

    created_at: datetime
    message_id: UUID


@dataclass(frozen=True)
class MemoryRow:
    notes: dict[str, Any] | None  # None while version is 0
    notes_tokens: int
    cursor: Cursor | None
    version: int
    failure_count: int
    updated_at: datetime | None = None  # last save or failure; the circuit breaker measures its cooldown from here


class MemoriesRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get(self, scope: Any) -> MemoryRow | None:
        """scope: anything with conversation_id, user_id, workspace_id, project_id (a MemoryScope)."""
        async with self._sessions() as session:
            row = await session.get(ConversationMemory, scope.conversation_id)
        if row is None:
            return None
        if (row.user_id, row.workspace_id, row.project_id) != (scope.user_id, scope.workspace_id, scope.project_id):
            log.warning(
                "memory_scope_mismatch conversation_id=%s request_id=%s",
                scope.conversation_id, getattr(scope, "request_id", None),
            )
            return None
        cursor = (
            Cursor(row.covered_until_at, row.covered_until_id)
            if row.covered_until_at is not None and row.covered_until_id is not None
            else None
        )
        return MemoryRow(
            notes=row.notes if row.version > 0 else None,
            notes_tokens=row.notes_tokens,
            cursor=cursor,
            version=row.version,
            failure_count=row.failure_count,
            updated_at=row.updated_at,
        )

    async def save(
        self,
        scope: Any,
        notes: dict[str, Any],
        *,
        notes_tokens: int,
        cursor: Cursor,
        expected_version: int | None,
    ) -> bool:
        """Write new notes if nobody else did since expected_version was read; False means someone did.

        expected_version None: there was no row, so insert one (losing to a concurrent insert returns False).
        """
        values = {
            "notes": notes,
            "notes_tokens": notes_tokens,
            "covered_until_at": cursor.created_at,
            "covered_until_id": cursor.message_id,
            "failure_count": 0,
            "last_error": None,
            "updated_at": func.now(),
        }
        async with self._sessions() as session, session.begin():
            if expected_version is None:
                result = await session.execute(
                    insert(ConversationMemory)
                    .values(
                        conversation_id=scope.conversation_id, user_id=scope.user_id,
                        workspace_id=scope.workspace_id, project_id=scope.project_id,
                        version=1, schema_version=1, **values,
                    )
                    .on_conflict_do_nothing(index_elements=["conversation_id"])
                )
            else:
                result = await session.execute(
                    update(ConversationMemory)
                    .where(
                        ConversationMemory.conversation_id == scope.conversation_id,
                        ConversationMemory.version == expected_version,
                    )
                    .values(version=ConversationMemory.version + 1, **values)
                )
        return (result.rowcount or 0) == 1  # type: ignore[attr-defined]

    async def save_requirements(
        self, scope: Any, notes: dict[str, Any], *, notes_tokens: int, expected_version: int | None,
    ) -> bool:
        """Write notes whose only change is generalRequirements (memory spec 7.8): the cursor stays put.

        Failure counters are left alone too: they belong to the fold. False means someone else wrote first.
        """
        async with self._sessions() as session, session.begin():
            if expected_version is None:
                result = await session.execute(
                    insert(ConversationMemory)
                    .values(
                        conversation_id=scope.conversation_id, user_id=scope.user_id,
                        workspace_id=scope.workspace_id, project_id=scope.project_id,
                        notes=notes, notes_tokens=notes_tokens, version=1, schema_version=1,
                    )
                    .on_conflict_do_nothing(index_elements=["conversation_id"])
                )
            else:
                result = await session.execute(
                    update(ConversationMemory)
                    .where(
                        ConversationMemory.conversation_id == scope.conversation_id,
                        ConversationMemory.version == expected_version,
                    )
                    .values(version=ConversationMemory.version + 1, notes=notes, notes_tokens=notes_tokens)
                )
        return (result.rowcount or 0) == 1  # type: ignore[attr-defined]

    async def record_failure(self, scope: Any, error: str) -> int:
        """Count one more failed update; notes and cursor stay as they are. Returns the failure count."""
        error = error[:ERROR_LIMIT]
        async with self._sessions() as session, session.begin():
            first = insert(ConversationMemory).values(
                conversation_id=scope.conversation_id, user_id=scope.user_id,
                workspace_id=scope.workspace_id, project_id=scope.project_id,
                notes={}, notes_tokens=0, version=0, schema_version=1, failure_count=1, last_error=error,
            )
            statement = first.on_conflict_do_update(
                index_elements=["conversation_id"],
                set_={
                    "failure_count": ConversationMemory.failure_count + 1,
                    "last_error": error,
                    "updated_at": func.now(),
                },
            ).returning(ConversationMemory.failure_count)
            return int((await session.execute(statement)).scalar_one())

    async def raw(self, conversation_id: UUID) -> ConversationMemory | None:
        """The stored row without the ownership check; for internal tools and tests."""
        async with self._sessions() as session:
            return await session.scalar(
                select(ConversationMemory).where(ConversationMemory.conversation_id == conversation_id)
            )
