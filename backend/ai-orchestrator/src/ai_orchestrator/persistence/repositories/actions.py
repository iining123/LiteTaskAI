from datetime import datetime
from typing import Any
from uuid import UUID

from sqlalchemy import select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.persistence.models import ActionProposalRow


class ActionsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def create(
        self,
        *,
        request_id: UUID,
        user_id: UUID,
        workspace_id: UUID,
        project_id: UUID,
        tool_id: str,
        args: dict[str, Any],
        args_hash: str,
        summary: str,
        confirm_by: str,
        approver_user_id: UUID | None,
        required_role: str | None,
        expires_at: datetime,
    ) -> ActionProposalRow:
        """Create an action in the HELD state: stored, but not shown to the user until released."""
        async with self._sessions() as session:
            async with session.begin():
                action = ActionProposalRow(
                    request_id=request_id,
                    user_id=user_id,
                    workspace_id=workspace_id,
                    project_id=project_id,
                    tool_id=tool_id,
                    args=args,
                    args_hash=args_hash,
                    summary=summary,
                    status="HELD",
                    confirm_by=confirm_by,
                    approver_user_id=approver_user_id,
                    required_role=required_role,
                    expires_at=expires_at,
                )
                session.add(action)
                await session.flush()
            return action

    async def get(self, action_id: UUID) -> ActionProposalRow | None:
        async with self._sessions() as session:
            return await session.get(ActionProposalRow, action_id)

    async def release(self, action_ids: list[UUID], expires_at: dict[UUID, datetime]) -> list[ActionProposalRow]:
        """Move HELD actions to PROPOSED with their final expiry; returns the ones actually released.

        Actions withdrawn in the meantime (for example by a cancel) stay withdrawn.
        """
        released = []
        async with self._sessions() as session:
            async with session.begin():
                for action_id in action_ids:
                    row = await session.scalar(
                        update(ActionProposalRow)
                        .where(ActionProposalRow.id == action_id, ActionProposalRow.status == "HELD")
                        .values(status="PROPOSED", expires_at=expires_at[action_id])
                        .returning(ActionProposalRow)
                    )
                    if row is not None:
                        released.append(row)
        return released

    async def withdraw(self, action_ids: list[UUID], *, reason: str, now: datetime) -> int:
        """Withdraw actions that are still HELD; returns how many were withdrawn."""
        if not action_ids:
            return 0
        return await self._withdraw(ActionProposalRow.id.in_(action_ids), ("HELD",), reason, now)

    async def withdraw_open(self, request_id: UUID, *, reason: str, now: datetime) -> int:
        """Withdraw every action of a request that has not started executing (HELD or PROPOSED)."""
        return await self._withdraw(ActionProposalRow.request_id == request_id, ("HELD", "PROPOSED"), reason, now)

    async def _withdraw(self, which: Any, statuses: tuple[str, ...], reason: str, now: datetime) -> int:
        async with self._sessions() as session:
            async with session.begin():
                result = await session.execute(
                    update(ActionProposalRow)
                    .where(which, ActionProposalRow.status.in_(statuses))
                    .values(status="WITHDRAWN", error_message=reason, executed_at=now)
                    .returning(ActionProposalRow.id)
                )
                return len(result.scalars().all())

    async def claim_for_execution(
        self, action_id: UUID, *, approved_by: UUID, args: dict[str, Any], args_hash: str, now: datetime
    ) -> bool:
        """Atomically transition a non-expired PROPOSED action to EXECUTING.

        The conditional update (``status = 'PROPOSED' AND expires_at > now``)
        ensures only one repeated or concurrent confirmation acquires the
        action. ``args`` contains the final parameters after permitted user
        edits.
        """
        async with self._sessions() as session:
            async with session.begin():
                result = await session.execute(
                    update(ActionProposalRow)
                    .where(
                        ActionProposalRow.id == action_id,
                        ActionProposalRow.status == "PROPOSED",
                        ActionProposalRow.expires_at > now,
                    )
                    .values(
                        status="EXECUTING",
                        approved_by=approved_by,
                        args=args,
                        args_hash=args_hash,
                    )
                    .returning(ActionProposalRow.id)
                )
                return result.scalar_one_or_none() is not None

    async def mark_executed(self, action_id: UUID, *, result: dict[str, Any], now: datetime) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(ActionProposalRow)
                    .where(ActionProposalRow.id == action_id)
                    .values(
                        status="EXECUTED",
                        result=result,
                        error_code=None,
                        error_message=None,
                        executed_at=now,
                    )
                )

    async def mark_failed(
        self, action_id: UUID, *, error_code: str | None, error_message: str, now: datetime
    ) -> None:
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(
                    update(ActionProposalRow)
                    .where(ActionProposalRow.id == action_id)
                    .values(
                        status="FAILED",
                        error_code=error_code,
                        error_message=error_message,
                        executed_at=now,
                    )
                )

    async def mark_rejected(self, action_id: UUID, *, now: datetime) -> bool:
        """Reject only a PROPOSED action and return whether the update succeeded."""
        async with self._sessions() as session:
            async with session.begin():
                result = await session.execute(
                    update(ActionProposalRow)
                    .where(ActionProposalRow.id == action_id, ActionProposalRow.status == "PROPOSED")
                    .values(status="REJECTED", executed_at=now)
                    .returning(ActionProposalRow.id)
                )
                return result.scalar_one_or_none() is not None

    async def expire_overdue(self, now: datetime) -> int:
        """Mark overdue PROPOSED actions as EXPIRED and return the number updated."""
        async with self._sessions() as session:
            async with session.begin():
                result = await session.execute(
                    update(ActionProposalRow)
                    .where(ActionProposalRow.status == "PROPOSED", ActionProposalRow.expires_at <= now)
                    .values(status="EXPIRED")
                    .returning(ActionProposalRow.id)
                )
                return len(result.scalars().all())

    async def list_for_request(self, request_id: UUID) -> list[ActionProposalRow]:
        async with self._sessions() as session:
            result = await session.scalars(
                select(ActionProposalRow)
                .where(ActionProposalRow.request_id == request_id)
                .order_by(ActionProposalRow.created_at.asc())
            )
            return list(result)
