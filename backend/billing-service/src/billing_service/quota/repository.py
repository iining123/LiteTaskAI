from datetime import datetime
from uuid import UUID

from sqlalchemy import BigInteger, CheckConstraint, DateTime, Index, Text, Uuid, select, update
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Mapped, mapped_column

from billing_service.persistence.models import Base


class Reservation(Base):
    __tablename__ = "reservations"
    __table_args__ = (
        CheckConstraint("requested >= 1 AND granted >= 0", name="ck_reservation_tokens"),
        CheckConstraint("status IN ('HELD','SETTLED','RELEASED','EXPIRED')", name="ck_reservation_status"),
        Index("ix_reservations_expiry", "status", "expires_at"),
    )
    id: Mapped[str] = mapped_column(Text, primary_key=True)
    request_id: Mapped[UUID] = mapped_column(Uuid, unique=True, nullable=False)
    workspace_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    user_id: Mapped[UUID] = mapped_column(Uuid, nullable=False)
    period_key: Mapped[str] = mapped_column(Text, nullable=False)
    requested: Mapped[int] = mapped_column(BigInteger, nullable=False)
    granted: Mapped[int] = mapped_column(BigInteger, nullable=False)
    status: Mapped[str] = mapped_column(Text, nullable=False)
    policy_version: Mapped[str] = mapped_column(Text, nullable=False)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class ReservationsRepository:
    def __init__(self, sessions):
        self.sessions = sessions

    async def get(self, reservation_id):
        async with self.sessions() as session:
            return await session.get(Reservation, reservation_id)

    async def save(self, values):
        async with self.sessions.begin() as session:
            statement = insert(Reservation).values(**values)
            await session.execute(
                statement.on_conflict_do_update(
                    index_elements=[Reservation.id],
                    set_={"granted": statement.excluded.granted},
                    where=Reservation.status == "HELD",
                )
            )

    async def status(self, reservation_id, status):
        async with self.sessions.begin() as session:
            await session.execute(
                update(Reservation)
                .where(
                    Reservation.id == reservation_id,
                    Reservation.status.in_(["HELD", "RELEASED", "EXPIRED"])
                    if status == "SETTLED"
                    else Reservation.status == "HELD",
                )
                .values(status=status)
            )

    async def granted(self, reservation_id, value):
        async with self.sessions.begin() as session:
            await session.execute(
                update(Reservation)
                .where(Reservation.id == reservation_id, Reservation.status == "HELD")
                .values(granted=value)
            )

    async def expired(self, now):
        async with self.sessions() as session:
            return list(
                (
                    await session.scalars(
                        select(Reservation).where(Reservation.status == "HELD", Reservation.expires_at <= now)
                    )
                ).all()
            )
