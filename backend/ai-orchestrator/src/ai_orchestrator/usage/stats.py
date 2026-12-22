"""Usage statistics for the AI Usage page (billing spec 3.4 and 4.3).

Every figure is attributed to the day its request started, in the workspace's timezone, never to
the time of each model call; so a request that starts at 23:59:50 and ends after midnight counts
on the earlier day, matching how billing assigns it to a period. Dates are workspace-local and
`end` is inclusive: the window is [start 00:00, end + 1 day 00:00) in that timezone.
"""

from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from datetime import UTC, date, datetime, time, timedelta
from typing import Any
from uuid import UUID
from zoneinfo import ZoneInfo

from sqlalchemy import Select, and_, case, func, select
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.contracts.usage_dashboard import (
    GroupBy,
    UsageBreakdownItem,
    UsageBreakdownView,
    UsagePoint,
    UsageRequestItem,
    UsageRequestsView,
    UsageSummaryView,
    UsageTimeseriesView,
)
from ai_orchestrator.orchestration.state_machine import TERMINAL
from ai_orchestrator.persistence.models import AiRequest, Message, RequestTransition, UsageRecord
from ai_orchestrator.usage.recorder import NON_BILLABLE
from ai_orchestrator.usage.reporter import request_mode

PREVIEW_CHARS = 80
# Model calls made by the orchestrator itself (intent, planner, synthesis) carry no agent id.
ORCHESTRATOR_KEY = "orchestrator"


@dataclass(frozen=True)
class StatsQuery:
    workspace_id: UUID
    user_id: UUID | None  # None: the whole workspace (administrators only)
    start: date
    end: date
    tz: ZoneInfo
    project_id: UUID | None = None

    @property
    def window(self) -> tuple[datetime, datetime]:
        lower = datetime.combine(self.start, time(), tzinfo=self.tz)
        upper = datetime.combine(self.end + timedelta(days=1), time(), tzinfo=self.tz)
        return lower.astimezone(UTC), upper.astimezone(UTC)

    def days(self) -> list[date]:
        return [self.start + timedelta(days=n) for n in range((self.end - self.start).days + 1)]


# The platform's own model cost (the background memory update) is not the user's usage (memory spec 7.4).
BILLABLE = func.coalesce(UsageRecord.dimensions[NON_BILLABLE].astext, "true") != "false"

TOKEN_COLUMNS = (
    func.coalesce(func.sum(UsageRecord.input_cache_hit_tokens), 0),
    func.coalesce(func.sum(UsageRecord.input_cache_miss_tokens), 0),
    func.coalesce(func.sum(UsageRecord.output_tokens), 0),
    func.coalesce(func.sum(UsageRecord.reasoning_tokens), 0),
)


def _tokens(row: Iterable[Any]) -> TokenUsage:
    hit, miss, output, reasoning = (int(value) for value in row)
    return TokenUsage(input_cache_hit=hit, input_cache_miss=miss, output=output, reasoning=reasoning)


class UsageStats:
    """estimatedCost is the platform's own model cost and is never shown to users, so these
    user-facing views always leave it null (billing spec 3.4)."""

    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    def _requests_filter(self, query: StatsQuery) -> list[Any]:
        lower, upper = query.window
        conditions = [
            AiRequest.workspace_id == query.workspace_id,
            AiRequest.started_at >= lower,
            AiRequest.started_at < upper,
        ]
        if query.user_id is not None:
            conditions.append(AiRequest.user_id == query.user_id)
        if query.project_id is not None:
            conditions.append(AiRequest.project_id == query.project_id)
        return conditions

    def _usage(self, query: StatsQuery, *columns: Any) -> Select[Any]:
        return (
            select(*columns, *TOKEN_COLUMNS)
            .select_from(UsageRecord)
            .join(AiRequest, AiRequest.id == UsageRecord.request_id)
            .where(*self._requests_filter(query), BILLABLE)
        )

    def _local_day(self, query: StatsQuery) -> Any:
        return func.date(func.timezone(query.tz.key, AiRequest.started_at))

    async def summary(self, query: StatsQuery) -> UsageSummaryView:
        async with self._sessions() as session:
            requests = await session.scalar(select(func.count(AiRequest.id)).where(*self._requests_filter(query)))
            rows: Sequence[Any] = (await session.execute(
                self._usage(query, UsageRecord.kind, func.count(UsageRecord.id)).group_by(UsageRecord.kind)
            )).all()
        view = UsageSummaryView(start=query.start, end=query.end, requests=requests or 0)
        for kind, calls, *token_values in rows:
            view.tokens = view.tokens + _tokens(token_values)
            if kind == "MODEL":
                view.model_calls += calls
            else:
                view.tool_calls += calls
        return view

    async def timeseries(self, query: StatsQuery) -> UsageTimeseriesView:
        day = self._local_day(query)
        async with self._sessions() as session:
            request_rows: Sequence[Any] = (await session.execute(
                select(day, func.count(AiRequest.id)).where(*self._requests_filter(query)).group_by(day)
            )).all()
            usage_rows: Sequence[Any] = (await session.execute(self._usage(query, day).group_by(day))).all()
        points = {d: UsagePoint(day=d) for d in query.days()}
        for d, count in request_rows:
            if d in points:
                points[d].requests = count
        for d, *token_values in usage_rows:
            if d in points:
                points[d].tokens = _tokens(token_values)
        return UsageTimeseriesView(start=query.start, end=query.end, points=list(points.values()))

    async def breakdown(self, query: StatsQuery, group_by: GroupBy) -> UsageBreakdownView:
        key: Any = {
            "agent": func.coalesce(UsageRecord.agent_id, ORCHESTRATOR_KEY),
            "model": UsageRecord.model,
            "tool": UsageRecord.tool_id,
            "project": AiRequest.project_id,
        }[group_by]
        statement = self._usage(
            query, key, func.count(UsageRecord.id), func.count(func.distinct(UsageRecord.request_id)),
        ).group_by(key)
        if group_by == "model":
            statement = statement.where(UsageRecord.kind == "MODEL")
        elif group_by == "tool":
            statement = statement.where(UsageRecord.kind == "TOOL")
        async with self._sessions() as session:
            rows: Sequence[Any] = (await session.execute(statement)).all()
        items = [
            UsageBreakdownItem(key=str(item_key), requests=requests, calls=calls, tokens=_tokens(token_values))
            for item_key, calls, requests, *token_values in rows
        ]
        items.sort(key=lambda item: (-item.tokens.total, -item.calls, item.key))
        return UsageBreakdownView(start=query.start, end=query.end, group_by=group_by, items=items)

    async def requests(self, query: StatsQuery, *, page: int, size: int) -> UsageRequestsView:
        """The caller's own requests, newest first; query.user_id must be the caller."""
        assert query.user_id is not None, "the request list only shows the caller's own requests"
        conditions = self._requests_filter(query)
        unmetered = func.coalesce(
            func.bool_or(UsageRecord.dimensions["metered"].astext == "false"), False,
        )
        usage = (
            select(UsageRecord.request_id.label("request_id"), *(c.label(f"t{i}") for i, c in enumerate(TOKEN_COLUMNS)),
                   unmetered.label("unmetered"))
            .where(BILLABLE)
            .group_by(UsageRecord.request_id)
            .subquery()
        )
        reason = (
            select(RequestTransition.reason)
            .where(
                RequestTransition.request_id == AiRequest.id,
                RequestTransition.to_state.in_([state.value for state in TERMINAL]),
            )
            .order_by(RequestTransition.id.desc())
            .limit(1)
            .scalar_subquery()
        )
        question = (
            select(func.left(Message.content, PREVIEW_CHARS))
            .where(and_(Message.request_id == AiRequest.id, Message.role == "USER"))
            .order_by(Message.created_at)
            .limit(1)
            .scalar_subquery()
        )
        async with self._sessions() as session:
            total = await session.scalar(select(func.count(AiRequest.id)).where(*conditions))
            rows: Sequence[Any] = (await session.execute(
                select(
                    AiRequest, reason, question,
                    usage.c.t0, usage.c.t1, usage.c.t2, usage.c.t3,
                    case((usage.c.unmetered.is_(True), False), else_=True),
                )
                .outerjoin(usage, usage.c.request_id == AiRequest.id)
                .where(*conditions)
                .order_by(AiRequest.started_at.desc(), AiRequest.id.desc())
                .offset((page - 1) * size)
                .limit(size)
            )).all()
        items = [
            UsageRequestItem(
                request_id=request.id,
                started_at=request.started_at,
                message_preview=preview,
                mode=request_mode(request),
                status=request.status,
                termination_reason=termination_reason,
                tokens=_tokens(value or 0 for value in (hit, miss, output, reasoning)),
                metered=metered,
            )
            for request, termination_reason, preview, hit, miss, output, reasoning, metered in rows
        ]
        return UsageRequestsView(start=query.start, end=query.end, page=page, size=size, total=total or 0, items=items)
