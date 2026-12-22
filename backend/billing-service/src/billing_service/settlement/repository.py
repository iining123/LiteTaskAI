from datetime import datetime
from uuid import UUID

from sqlalchemy import BigInteger, DateTime, Index, Text, Uuid, func, select
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import Mapped, mapped_column

from billing_service.persistence.models import Base


class UsageEvent(Base):
    __tablename__ = "usage_events"
    request_id: Mapped[UUID] = mapped_column(Uuid, primary_key=True)
    payload: Mapped[dict] = mapped_column(JSONB, nullable=False)
    applied_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    settlement_result: Mapped[dict | None] = mapped_column(JSONB)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class LedgerEntry(Base):
    __tablename__ = "ledger_entries"
    __table_args__ = (Index("ix_ledger_workspace_period", "workspace_id", "period_key"),)
    request_id: Mapped[UUID] = mapped_column(Uuid, primary_key=True)
    entry_type: Mapped[str] = mapped_column(Text, primary_key=True)
    id: Mapped[UUID] = mapped_column(Uuid, unique=True, nullable=False)
    workspace_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    user_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    period_key: Mapped[str] = mapped_column(Text, nullable=False)
    capability: Mapped[str] = mapped_column(Text, nullable=False)
    input_cache_hit: Mapped[int] = mapped_column(BigInteger, nullable=False)
    input_cache_miss: Mapped[int] = mapped_column(BigInteger, nullable=False)
    output: Mapped[int] = mapped_column(BigInteger, nullable=False)
    reasoning: Mapped[int] = mapped_column(BigInteger, nullable=False)
    billable_tokens: Mapped[int] = mapped_column(BigInteger, nullable=False)
    payer: Mapped[str] = mapped_column(Text, nullable=False)
    termination_reason: Mapped[str] = mapped_column(Text, nullable=False)
    policy_version: Mapped[str] = mapped_column(Text, nullable=False)
    reservation_id: Mapped[str | None] = mapped_column(Text)
    granted_tokens: Mapped[int] = mapped_column(BigInteger, nullable=False)
    quota_limit: Mapped[int] = mapped_column(BigInteger, nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


async def primary_entry(session, request_id):
    return await session.scalar(
        select(LedgerEntry).where(
            LedgerEntry.request_id == request_id, LedgerEntry.entry_type != "OVERAGE_CARRY"
        )
    )
