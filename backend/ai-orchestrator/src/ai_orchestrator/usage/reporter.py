"""Terminal usage reporting: one ai.usage.recorded event per finished request (billing spec 3.2).

The event is written to the outbox in its own transaction, so a restart never loses it. It then
reaches billing by two paths (billing spec v1.1 3.2a): straight away over HTTP (DirectUsageSender),
and through RabbitMQ by OutboxRelay unless the HTTP call already succeeded. Billing deduplicates by
requestId, so either may arrive first. Every terminal state is reported, including failures and
cancellations; billing decides who pays from terminationReason.

lookup() serves billing's expiry review (v1.1 3.2b): it returns the stored event for a request, and
rebuilds and stores it if the terminal report never got written.
"""

import logging
from collections.abc import Sequence
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.contracts.usage_recorded import ROUTING_KEY, UsageRecorded, UsageStep
from ai_orchestrator.orchestration.state_machine import TERMINAL
from ai_orchestrator.persistence.models import AiRequest, OutboxEvent, RequestTransition, UsageRecord
from ai_orchestrator.tracing.integration_events import IntegrationEvents
from ai_orchestrator.usage.direct import DirectUsageSender
from ai_orchestrator.usage.recorder import NON_BILLABLE

log = logging.getLogger(__name__)

# Fallback when a terminal transition did not set status; every current path sets it.
STATUS_BY_STATE = {"COMPLETED": "SUCCEEDED", "FAILED": "FAILED", "CANCELLED": "CANCELLED"}


def request_mode(request: AiRequest) -> str:
    """The request's final mode: DIRECT for a chosen agent, else the intent result.

    An automatic request that ended before intent classification keeps AUTO, as the meta event
    announced it.
    """
    if request.requested_agent_id:
        return "DIRECT"
    return request.mode or "AUTO"


def _tokens(record: UsageRecord) -> TokenUsage:
    return TokenUsage(
        input_cache_hit=record.input_cache_hit_tokens,
        input_cache_miss=record.input_cache_miss_tokens,
        output=record.output_tokens,
        reasoning=record.reasoning_tokens,
    )


def build_usage_event(
    request: AiRequest, records: Sequence[UsageRecord], *, capability: str, termination_reason: str,
) -> UsageRecorded:
    steps = []
    for record in records:
        dimensions = dict(record.dimensions or {})
        if dimensions.pop(NON_BILLABLE, True) is False:
            continue  # platform cost (memory update), never charged (memory spec 7.4)
        metered = dimensions.pop("metered", True)
        estimated = dimensions.pop("estimated", False)
        steps.append(UsageStep(
            kind=record.kind,  # type: ignore[arg-type]  # MODEL / TOOL, written only by UsageRecorder
            agent_id=record.agent_id, agent_run_id=record.agent_run_id,
            model=record.model, provider=record.provider, tool_id=record.tool_id,
            tokens=_tokens(record), latency_ms=record.latency_ms, status=record.status,
            dimensions=dimensions, metered=metered, estimated=estimated,
        ))
    # Totals add up every step. Today only model calls carry tokens, so this equals the model sum;
    # a Tool that later reports its own usage (document Q&A) is then included without a change here.
    totals = sum((step.tokens for step in steps), TokenUsage())
    return UsageRecorded(
        request_id=request.id,
        workspace_id=request.workspace_id,
        user_id=request.user_id,
        reservation_id=request.reservation_id,
        capability=capability,
        mode=request_mode(request),
        status=request.status or STATUS_BY_STATE[request.state],  # type: ignore[arg-type]
        termination_reason=termination_reason,
        started_at=request.started_at,
        finished_at=request.finished_at or request.started_at,
        totals=totals,
        steps=steps,
    )


class UsageReporter:
    def __init__(
        self,
        sessions: async_sessionmaker[AsyncSession],
        capability: str,
        integration_events: IntegrationEvents,
        *,
        mq_enabled: bool = False,
        direct: DirectUsageSender | None = None,
    ) -> None:
        self._sessions = sessions
        self._capability = capability
        self._integration = integration_events
        self._mq_enabled = mq_enabled
        self._direct = direct

    async def report(
        self, request_id: UUID, termination_reason: str, *, trace_id: str | None = None, deliver_direct: bool = True,
    ) -> bool:
        """Write the request's usage event to the outbox, then try path 1; True once it is stored.

        False means reporting is switched off (MQ_ENABLED=false), in which case nothing is
        written. Writing twice for the same request keeps the first event, and path 1 always sends
        the stored event so billing sees identical content on both paths.
        """
        if not self._mq_enabled:
            return False
        request: AiRequest | None = None
        stored: OutboxEvent | None = None
        try:
            async with self._sessions() as session, session.begin():
                request = await session.get(AiRequest, request_id)
                if request is None:
                    raise LookupError(f"request {request_id} not found")
                records = (await session.scalars(
                    select(UsageRecord).where(UsageRecord.request_id == request_id)
                    .order_by(UsageRecord.created_at, UsageRecord.id)
                )).all()
                event = build_usage_event(
                    request, records, capability=self._capability, termination_reason=termination_reason,
                )
                await session.execute(
                    insert(OutboxEvent)
                    .values(
                        event_type=ROUTING_KEY, message_id=str(request_id), trace_id=trace_id,
                        payload=event.model_dump(mode="json", by_alias=True), attempts=0,
                    )
                    .on_conflict_do_nothing(constraint="uq_outbox_event_message")
                )
                stored = await session.scalar(select(OutboxEvent).where(
                    OutboxEvent.event_type == ROUTING_KEY, OutboxEvent.message_id == str(request_id),
                ))
        except Exception as error:
            self._integration.record(
                "orch.usage.outbox_written", "ERROR", trace_id=trace_id, request_id=request_id,
                reservation_id=request.reservation_id if request else None,
                workspace_id=request.workspace_id if request else None,
                user_id=request.user_id if request else None,
                detail={"terminationReason": termination_reason, "error": type(error).__name__},
            )
            raise
        self._integration.record(
            "orch.usage.outbox_written", "OK", trace_id=trace_id, request_id=request_id,
            reservation_id=event.reservation_id, workspace_id=event.workspace_id, user_id=event.user_id,
            detail={
                "status": event.status,
                "terminationReason": termination_reason,
                "totalTokens": event.totals.total,
                "stepCount": len(event.steps),
                "unmeteredSteps": sum(not step.metered for step in event.steps),
            },
        )
        if deliver_direct and self._direct is not None and stored is not None and stored.published_at is None:
            await self._deliver_direct(stored, trace_id)
        return True

    async def _deliver_direct(self, row: OutboxEvent, trace_id: str | None) -> None:
        payload = row.payload
        outcome, detail = await self._direct.send(payload, trace_id)  # type: ignore[union-attr]
        if outcome == "OK":
            try:
                async with self._sessions() as session, session.begin():
                    # SKIP LOCKED: if the relay holds the row it is sending it now; billing dedups.
                    locked = await session.scalar(
                        select(OutboxEvent)
                        .where(OutboxEvent.id == row.id, OutboxEvent.published_at.is_(None))
                        .with_for_update(skip_locked=True)
                    )
                    if locked is not None:
                        locked.published_at = datetime.now(UTC)
                        locked.delivered_via = "HTTP"
            except Exception:
                # Billing has the event; the relay will send a copy that billing ignores.
                log.warning("Could not mark outbox event %s delivered", row.message_id, exc_info=True)
        latency = detail.pop("latencyMs", None)
        self._integration.record(
            "orch.usage.direct", outcome, trace_id=trace_id, request_id=_uuid(payload.get("requestId")),
            reservation_id=payload.get("reservationId"), workspace_id=_uuid(payload.get("workspaceId")),
            user_id=_uuid(payload.get("userId")), latency_ms=latency, detail=detail,
        )

    async def lookup(self, request_id: UUID) -> tuple[str, dict[str, Any] | None]:
        """What billing's expiry review needs to know about a request (v1.1 3.2b).

        REPORTED with the stored event; RUNNING while it has not finished; DISABLED when usage
        reporting is switched off; NOT_FOUND when this service has no such request.
        """
        async with self._sessions() as session:
            row = await session.scalar(select(OutboxEvent).where(
                OutboxEvent.event_type == ROUTING_KEY, OutboxEvent.message_id == str(request_id),
            ))
            if row is not None:
                return "REPORTED", row.payload
            request = await session.get(AiRequest, request_id)
            if request is None:
                return "NOT_FOUND", None
            terminal = {state.value for state in TERMINAL}
            if request.state not in terminal:
                return "RUNNING", None
            reason = await session.scalar(
                select(RequestTransition.reason)
                .where(RequestTransition.request_id == request_id, RequestTransition.to_state.in_(terminal))
                .order_by(RequestTransition.id.desc())
                .limit(1)
            )
        if not self._mq_enabled:
            return "DISABLED", None
        # The terminal report never got written (it failed or the service stopped first): write it now.
        await self.report(request_id, reason or "REQUEST_FAILED", deliver_direct=False)
        async with self._sessions() as session:
            row = await session.scalar(select(OutboxEvent).where(
                OutboxEvent.event_type == ROUTING_KEY, OutboxEvent.message_id == str(request_id),
            ))
        return "REPORTED", row.payload if row is not None else None


def _uuid(value: Any) -> UUID | None:
    try:
        return UUID(value) if value else None
    except (TypeError, ValueError):
        return None
