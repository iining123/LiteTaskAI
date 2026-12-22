from datetime import datetime
from typing import Any
from uuid import UUID

from sqlalchemy import delete, func, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from billing_service.periods import compute_period
from billing_service.persistence.models import IntegrationEvent, MemberCap, PolicyVersion, Subscription
from billing_service.policy.models import BillingPolicy


class SubscriptionsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get(self, workspace_id: UUID) -> Subscription | None:
        async with self._sessions() as session:
            return await session.get(Subscription, workspace_id)

    async def get_or_create(
        self, workspace_id: UUID, plan_name: str, anchor_day: int, timezone: str
    ) -> Subscription:
        async with self._sessions.begin() as session:
            await session.execute(
                insert(Subscription)
                .values(
                    workspace_id=workspace_id, plan_name=plan_name, anchor_day=anchor_day, timezone=timezone
                )
                .on_conflict_do_nothing(index_elements=[Subscription.workspace_id])
            )
            row = await session.get(Subscription, workspace_id)
            if row is None:
                raise RuntimeError("Subscription could not be retrieved")
            session.expunge(row)
            return row

    async def list_all(self) -> list[Subscription]:
        async with self._sessions() as session:
            return list(
                (await session.scalars(select(Subscription).order_by(Subscription.workspace_id))).all()
            )

    @staticmethod
    def _activate_pending(row: Subscription, now: datetime) -> None:
        if now.tzinfo is None or now.utcoffset() is None:
            raise ValueError("now must be a timezone-aware datetime")
        if (
            row.pending_plan_name is not None
            and row.pending_effective_at is not None
            and row.pending_effective_at <= now
        ):
            row.plan_name = row.pending_plan_name
            row.pending_plan_name = None
            row.pending_effective_at = None

    async def activate_due(self, workspace_id: UUID, now: datetime) -> Subscription:
        async with self._sessions.begin() as session:
            row = await session.scalar(
                select(Subscription).where(Subscription.workspace_id == workspace_id).with_for_update()
            )
            if row is None:
                raise LookupError("Subscription does not exist")
            self._activate_pending(row, now)
            await session.flush()
            await session.refresh(row)
            session.expunge(row)
            return row

    async def change_plan(
        self,
        workspace_id: UUID,
        plan_name: str,
        quotas: dict[str, int],
        now: datetime,
        reset_anchor: str,
    ) -> Subscription:
        if reset_anchor not in {"subscription_day", "calendar_month"}:
            raise ValueError("Unknown reset_anchor")
        async with self._sessions.begin() as session:
            row = await session.scalar(
                select(Subscription).where(Subscription.workspace_id == workspace_id).with_for_update()
            )
            if row is None:
                raise LookupError("Subscription does not exist")
            self._activate_pending(row, now)
            if plan_name not in quotas or row.plan_name not in quotas:
                raise ValueError("Plan must reference a configured quota")
            if quotas[plan_name] < quotas[row.plan_name]:
                anchor_day = 1 if reset_anchor == "calendar_month" else row.anchor_day
                _, _, next_reset_at = compute_period(anchor_day, row.timezone, now)
                row.pending_plan_name = plan_name
                row.pending_effective_at = next_reset_at
            else:
                row.plan_name = plan_name
                row.pending_plan_name = None
                row.pending_effective_at = None
            await session.flush()
            await session.refresh(row)
            session.expunge(row)
            return row

    async def update_plan(
        self,
        workspace_id: UUID,
        plan_name: str,
        pending_plan_name: str | None = None,
        pending_effective_at: datetime | None = None,
    ) -> Subscription:
        if (pending_plan_name is None) != (pending_effective_at is None):
            raise ValueError("Pending plan and effective time must be provided together")
        if pending_effective_at is not None and (
            pending_effective_at.tzinfo is None or pending_effective_at.utcoffset() is None
        ):
            raise ValueError("Pending effective time must be timezone-aware")
        async with self._sessions.begin() as session:
            row = await session.scalar(
                select(Subscription).where(Subscription.workspace_id == workspace_id).with_for_update()
            )
            if row is None:
                raise LookupError("Subscription does not exist")
            row.plan_name = plan_name
            row.pending_plan_name = pending_plan_name
            row.pending_effective_at = pending_effective_at
            await session.flush()
            await session.refresh(row)
            session.expunge(row)
            return row


class MemberCapsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get(self, workspace_id: UUID, user_id: UUID | None) -> int | None:
        async with self._sessions() as session:
            return await session.scalar(
                select(MemberCap.cap).where(
                    MemberCap.workspace_id == workspace_id,
                    MemberCap.subject == (str(user_id) if user_id is not None else "default"),
                )
            )

    async def overrides(self, workspace_id: UUID) -> dict[UUID, int]:
        async with self._sessions() as session:
            rows = await session.execute(
                select(MemberCap.subject, MemberCap.cap).where(
                    MemberCap.workspace_id == workspace_id,
                    MemberCap.subject != "default",
                    MemberCap.cap.is_not(None),
                )
            )
            return {UUID(subject): cap for subject, cap in rows if cap is not None}

    async def set(self, workspace_id: UUID, user_id: UUID | None, cap: int | None) -> None:
        if cap is not None and (type(cap) is not int or cap < 0):
            raise ValueError("cap must be a nonnegative integer or null")
        subject = str(user_id) if user_id is not None else "default"
        async with self._sessions.begin() as session:
            if cap is None:
                await session.execute(
                    delete(MemberCap).where(
                        MemberCap.workspace_id == workspace_id, MemberCap.subject == subject
                    )
                )
            else:
                await session.execute(
                    insert(MemberCap)
                    .values(workspace_id=workspace_id, subject=subject, cap=cap)
                    .on_conflict_do_update(
                        index_elements=[MemberCap.workspace_id, MemberCap.subject],
                        set_={"cap": cap, "updated_at": func.now()},
                    )
                )


class PolicyVersionsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def store(self, policy: BillingPolicy, source: str) -> None:
        document = policy.model_dump(mode="json")
        async with self._sessions.begin() as session:
            inserted = await session.scalar(
                insert(PolicyVersion)
                .values(version=policy.version, document=document, source=source)
                .on_conflict_do_nothing(index_elements=[PolicyVersion.version])
                .returning(PolicyVersion.version)
            )
            if inserted is None:
                existing = await session.get(PolicyVersion, policy.version)
                if existing is None or existing.document != document:
                    raise ValueError("Policy version already exists with different content")


class IntegrationEventsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def insert(self, event: dict[str, Any]) -> None:
        async with self._sessions.begin() as session:
            session.add(IntegrationEvent(**event))

    async def query(
        self, request_id: UUID | None = None, trace_id: str | None = None
    ) -> list[dict[str, Any]]:
        if request_id is None and not trace_id:
            raise ValueError("request_id or trace_id is required")
        statement = select(IntegrationEvent)
        if request_id is not None:
            statement = statement.where(IntegrationEvent.request_id == request_id)
        if trace_id is not None:
            statement = statement.where(IntegrationEvent.trace_id == trace_id)
        statement = statement.order_by(IntegrationEvent.occurred_at, IntegrationEvent.id)
        async with self._sessions() as session:
            rows = await session.scalars(statement)
            return [
                {column.name: getattr(row, column.name) for column in IntegrationEvent.__table__.columns}
                for row in rows
            ]

    async def purge_before(self, cutoff: datetime) -> None:
        async with self._sessions.begin() as session:
            await session.execute(delete(IntegrationEvent).where(IntegrationEvent.occurred_at < cutoff))
