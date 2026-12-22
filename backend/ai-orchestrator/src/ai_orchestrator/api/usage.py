"""用量统计接口（billing 文档 3.4）。数据从 usage_records 按请求的 startedAt 归日聚合。

scope=me（默认）只统计调用者本人；scope=workspace 统计整个工作区，先经 core-service 校验 OWNER/ADMIN，
否则 403 + 40302。/requests 永远只返回调用者本人的请求。
"""

from datetime import date
from typing import Annotated
from uuid import UUID
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from fastapi import APIRouter, Depends, Query

from ai_orchestrator.api.deps import current_user, get_container
from ai_orchestrator.container import Container
from ai_orchestrator.contracts.usage_dashboard import (
    GroupBy,
    Scope,
    UsageBreakdownView,
    UsageRequestsView,
    UsageSummaryView,
    UsageTimeseriesView,
)
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.usage.stats import StatsQuery

router = APIRouter(prefix="/api/v1/ai/usage", tags=["usage"])

User = Annotated[UserContext, Depends(current_user)]
AppContainer = Annotated[Container, Depends(get_container)]
MAX_DAYS = 366


def _zone(tz: str) -> ZoneInfo:
    try:
        return ZoneInfo(tz)
    except (ZoneInfoNotFoundError, ValueError) as e:
        raise AiError(ErrorCode.INVALID_ARGUMENT, "tz must be an IANA timezone name") from e


def _dates(start: date, end: date) -> None:
    if end < start:
        raise AiError(ErrorCode.INVALID_ARGUMENT, "end must not be before start")
    if (end - start).days >= MAX_DAYS:
        raise AiError(ErrorCode.INVALID_ARGUMENT, f"The date range is limited to {MAX_DAYS} days")


async def stats_query(
    user: User,
    container: AppContainer,
    start: date,
    end: date,
    workspace_id: UUID,
    tz: str,
    scope: Scope = "me",
    project_id: Annotated[UUID | None, Query()] = None,
) -> StatsQuery:
    _dates(start, end)
    zone = _zone(tz)
    if scope == "workspace":
        await container.workspace_admin.require(user, workspace_id)
    return StatsQuery(
        workspace_id=workspace_id, user_id=user.user_id if scope == "me" else None,
        start=start, end=end, tz=zone, project_id=project_id,
    )


Stats = Annotated[StatsQuery, Depends(stats_query)]


@router.get("/summary", response_model=UsageSummaryView)
async def usage_summary(query: Stats, container: AppContainer):
    return await container.usage_stats.summary(query)


@router.get("/timeseries", response_model=UsageTimeseriesView)
async def usage_timeseries(query: Stats, container: AppContainer):
    return await container.usage_stats.timeseries(query)


@router.get("/breakdown", response_model=UsageBreakdownView)
async def usage_breakdown(query: Stats, container: AppContainer, group_by: GroupBy):
    return await container.usage_stats.breakdown(query, group_by)


@router.get("/requests", response_model=UsageRequestsView)
async def usage_requests(
    user: User,
    container: AppContainer,
    start: date,
    end: date,
    workspace_id: UUID,
    tz: str,
    project_id: Annotated[UUID | None, Query()] = None,
    page: Annotated[int, Query(ge=1)] = 1,
    size: Annotated[int, Query(ge=1, le=100)] = 20,
):
    _dates(start, end)
    query = StatsQuery(
        workspace_id=workspace_id, user_id=user.user_id, start=start, end=end, tz=_zone(tz), project_id=project_id,
    )
    return await container.usage_stats.requests(query, page=page, size=size)
