import os
import socket
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any
from uuid import NAMESPACE_URL, UUID, uuid5

from sqlalchemy import and_, func, or_, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.orchestration.state_machine import LEASED, RequestState, sources
from ai_orchestrator.persistence.models import AiRequest, Conversation, Message, RequestTransition


@dataclass(frozen=True)
class AdmissionResult:
    """Stable P3-to-P1 admission contract.

    ``created`` indicates whether this transaction actually created the
    request.
    """

    request: AiRequest
    created: bool


@dataclass(frozen=True)
class Transitioned:
    """A committed state change, with what the caller needs for its side effects."""

    request_id: UUID
    from_state: RequestState
    to_state: RequestState
    user_id: UUID
    reservation_id: str | None


def default_instance_id() -> str:
    return f"{socket.gethostname()}:{os.getpid()}"


class RequestsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession], instance_id: str | None = None) -> None:
        self._sessions = sessions
        # Recorded as the actor of every transition and as the owner of running requests.
        self.instance_id = instance_id or default_instance_id()

    async def admit(
        self,
        *,
        client_request_id: UUID,
        user_id: UUID,
        workspace_id: UUID,
        project_id: UUID,
        conversation_id: UUID | None,
        message: str,
        message_tokens: int,
        task_id: UUID | None,
        requested_agent_id: str | None,
        budget: dict[str, Any],
        reservation_id: str | None = None,
    ) -> AdmissionResult:
        """Run the P3-owned admission transaction; P1 must call, not duplicate, it.

        In one transaction, validate that an existing conversation belongs to
        the user, workspace, and project (or create one titled ``message[:200]``);
        create an ADMITTED request; add a USER message linked to ``request_id``;
        update ``last_message_at``; then return
        ``AdmissionResult(request, created=True)``.

        Idempotency is scoped to ``(user_id, client_request_id)``. An existing
        request returns ``created=False`` without writes. For concurrent calls,
        recover only from ``uq_ai_requests_client_request``: roll back the
        entire transaction, including a newly created conversation or message,
        then use a new transaction to retrieve the original request. Never
        swallow any other IntegrityError or compose this flow from separately
        committed ``create`` and ``add_message`` calls.

        P3 verifies same-key concurrency, cross-user key reuse, transaction
        rollback, and conversation ownership in PostgreSQL. P1 owns Redis
        counters, project access, billing, and meta events. When
        ``created=False``, P1 compensates only resources obtained by the
        current attempt and must not release the original request's resources.
        """
        existing = await self.find_by_client_request_id(user_id, client_request_id)
        if existing is not None:
            return AdmissionResult(existing, created=False)

        try:
            async with self._sessions() as session:
                async with session.begin():
                    if conversation_id is None:
                        conversation = Conversation(
                            user_id=user_id,
                            workspace_id=workspace_id,
                            project_id=project_id,
                            title=message[:200],
                        )
                        session.add(conversation)
                        await session.flush()
                    else:
                        existing_conversation = await session.scalar(
                            select(Conversation).where(Conversation.id == conversation_id).with_for_update()
                        )
                        if existing_conversation is None or (
                            existing_conversation.extra.get("historyDeletedAt")
                            or existing_conversation.user_id != user_id
                            or existing_conversation.workspace_id != workspace_id
                            or existing_conversation.project_id != project_id
                        ):
                            raise AiError(
                                ErrorCode.PROJECT_FORBIDDEN,
                                "You do not have access to this conversation",
                            )
                        conversation = existing_conversation

                    request = AiRequest(
                        # Match the idempotency key supplied to billing before admission.
                        id=uuid5(NAMESPACE_URL, f"{user_id}:{client_request_id}"),
                        client_request_id=client_request_id,
                        user_id=user_id,
                        workspace_id=workspace_id,
                        project_id=project_id,
                        conversation_id=conversation.id,
                        task_id=task_id,
                        requested_agent_id=requested_agent_id,
                        state="ADMITTED",
                        reservation_id=reservation_id,
                        budget=budget,
                    )
                    session.add(request)
                    await session.flush()
                    session.add(
                        RequestTransition(
                            request_id=request.id,
                            from_state=None,
                            to_state=RequestState.ADMITTED,
                            reason="admitted",
                            actor=self.instance_id,
                        )
                    )
                    session.add(
                        Message(
                            conversation_id=conversation.id,
                            workspace_id=workspace_id,
                            request_id=request.id,
                            role="USER",
                            content=message,
                            tokens=message_tokens,
                        )
                    )
                    await session.execute(
                        update(Conversation)
                        .where(Conversation.id == conversation.id)
                        .values(last_message_at=func.now())
                    )
                    await session.flush()
                return AdmissionResult(request, created=True)
        except IntegrityError as exc:
            if not _is_client_request_conflict(exc):
                # Deterministic IDs can make the same-key race hit the primary key first.
                if _is_client_request_conflict(exc, ("ai_requests_pkey",)):
                    existing = await self.find_by_client_request_id(user_id, client_request_id)
                    if existing is not None and existing.id == uuid5(
                        NAMESPACE_URL, f"{user_id}:{client_request_id}"
                    ):
                        return AdmissionResult(existing, created=False)
                raise

        # A concurrent transaction won the idempotency key. It has fully committed
        # before PostgreSQL exposes the unique-constraint error to this transaction.
        async with self._sessions() as session:
            async with session.begin():
                existing = await session.scalar(
                    select(AiRequest).where(
                        AiRequest.user_id == user_id,
                        AiRequest.client_request_id == client_request_id,
                    )
                )
            if existing is not None:
                return AdmissionResult(existing, created=False)
        raise RuntimeError("Idempotency conflict occurred but no committed AI request was found")

    async def find_by_client_request_id(self, user_id: UUID, client_request_id: UUID) -> AiRequest | None:
        """Return an existing request when a user resubmits a clientRequestId."""
        async with self._sessions() as session:
            return await session.scalar(
                select(AiRequest).where(
                    AiRequest.user_id == user_id,
                    AiRequest.client_request_id == client_request_id,
                )
            )

    async def get(self, request_id: UUID) -> AiRequest | None:
        async with self._sessions() as session:
            return await session.get(AiRequest, request_id)

    async def states(self, request_ids: list[UUID]) -> dict[UUID, str]:
        """Current state of each request; the memory update reads which turns were cancelled or failed."""
        if not request_ids:
            return {}
        async with self._sessions() as session:
            rows = await session.execute(
                select(AiRequest.id, AiRequest.state).where(AiRequest.id.in_(request_ids))
            )
            return {request_id: state for request_id, state in rows}

    async def update(
        self,
        request_id: UUID,
        *,
        mode: str | None = None,
        status: str | None = None,
        reservation_id: str | None = None,
        result: dict[str, Any] | None = None,
        error_code: int | None = None,
        finished_at: datetime | None = None,
    ) -> None:
        """Update only fields passed with non-None values. State changes go through transition()."""
        values = {
            field: value
            for field, value in {
                "mode": mode,
                "status": status,
                "reservation_id": reservation_id,
                "result": result,
                "error_code": error_code,
                "finished_at": finished_at,
            }.items()
            if value is not None
        }
        if not values:
            return
        async with self._sessions() as session:
            async with session.begin():
                await session.execute(update(AiRequest).where(AiRequest.id == request_id).values(**values))

    async def transition(
        self,
        request_id: UUID,
        target: RequestState,
        *,
        reason: str,
        status: str | None = None,
        result: dict[str, Any] | None = None,
        error_code: int | None = None,
        finished_at: datetime | None = None,
    ) -> Transitioned | None:
        """The only way to change a request's state; returns None when the move is not allowed now.

        The row is locked and its current state checked against the state machine in one
        transaction, so concurrent callers (another instance, a cancel, the sweeper) cannot both
        move the same request: the loser sees the winner's state and gets None. Each committed move
        is recorded in ai_request_transitions in the same transaction. Entering a leased state
        makes this instance the owner and starts its heartbeat.
        """
        async with self._sessions() as session:
            async with session.begin():
                row = (
                    await session.execute(
                        select(AiRequest.state, AiRequest.user_id, AiRequest.reservation_id)
                        .where(AiRequest.id == request_id)
                        .with_for_update()
                    )
                ).one_or_none()
                if row is None or row.state not in sources(target):
                    return None
                values: dict[str, Any] = {
                    field: value
                    for field, value in {
                        "status": status,
                        "result": result,
                        "error_code": error_code,
                        "finished_at": finished_at,
                    }.items()
                    if value is not None
                }
                if target in LEASED:
                    values.update(owner=self.instance_id, heartbeat_at=func.now())
                await session.execute(
                    update(AiRequest).where(AiRequest.id == request_id).values(state=target.value, **values)
                )
                session.add(
                    RequestTransition(
                        request_id=request_id,
                        from_state=row.state,
                        to_state=target.value,
                        reason=reason[:200],
                        actor=self.instance_id,
                    )
                )
        return Transitioned(request_id, RequestState(row.state), target, row.user_id, row.reservation_id)

    async def claim_for_run(self, request_id: UUID) -> bool:
        """Atomically claim cross-process execution and return True only after commit.

        Only ADMITTED requests transition to RUNNING. Repeated, terminal, and
        nonexistent requests return False. A caller that does not acquire the
        request must not publish events, close the stream, or decrement the
        concurrency count.
        """
        return await self.transition(request_id, RequestState.RUNNING, reason="claimed for run") is not None

    async def heartbeat(self, request_id: UUID) -> bool:
        """Renew this instance's lease. False means the request is no longer ours to run.

        That happens when it was cancelled, failed by the sweeper, or finished.
        """
        async with self._sessions() as session:
            async with session.begin():
                renewed = await session.scalar(
                    update(AiRequest)
                    .where(
                        AiRequest.id == request_id,
                        AiRequest.state.in_([state.value for state in LEASED]),
                        AiRequest.owner == self.instance_id,
                    )
                    .values(heartbeat_at=func.now())
                    .returning(AiRequest.id)
                )
        return renewed is not None

    async def list_stale(self, *, stale_after: timedelta, limit: int = 100) -> list[AiRequest]:
        """Requests whose owner stopped: leased without a heartbeat, or admitted but never claimed.

        Times are compared with the database clock, so instances with skewed clocks agree.
        """
        cutoff = func.now() - stale_after
        async with self._sessions() as session:
            result = await session.scalars(
                select(AiRequest)
                .where(
                    or_(
                        and_(
                            AiRequest.state.in_([state.value for state in LEASED]),
                            or_(AiRequest.heartbeat_at.is_(None), AiRequest.heartbeat_at < cutoff),
                        ),
                        and_(AiRequest.state == RequestState.ADMITTED.value, AiRequest.started_at < cutoff),
                    )
                )
                .order_by(AiRequest.started_at.asc())
                .limit(limit)
            )
            return list(result)


def _is_client_request_conflict(
    error: IntegrityError, names: tuple[str, ...] = ("uq_ai_requests_client_request",)
) -> bool:
    """Only recover the documented idempotency race; other database faults must surface."""
    pending: list[BaseException | None] = [error]
    seen: set[int] = set()
    while pending:
        current = pending.pop()
        if current is None or id(current) in seen:
            continue
        seen.add(id(current))
        constraint = getattr(current, "constraint_name", None)
        if constraint is None:
            constraint = getattr(getattr(current, "diag", None), "constraint_name", None)
        if constraint in names:
            return True
        pending.extend((getattr(current, "orig", None), current.__cause__, current.__context__))
    return False
