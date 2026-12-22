"""内部排查接口（billing 文档 5.3）：按 requestId 或 traceId 返回编排器侧的对接埋点。

不经过 Gateway，只在内部网络可达；backend/scripts/trace_request.sh 把它和 billing 的同名接口合并输出。
"""

from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Query

from ai_orchestrator.api.deps import get_container
from ai_orchestrator.container import Container
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.messaging.outbox import outbox_backlog

router = APIRouter(prefix="/internal/v1/debug", tags=["debug"])


@router.get("/events")
async def integration_events(
    container: Annotated[Container, Depends(get_container)],
    request_id: Annotated[UUID | None, Query()] = None,
    trace_id: Annotated[str | None, Query()] = None,
) -> dict:
    if request_id is None and not trace_id:
        raise AiError(ErrorCode.INVALID_ARGUMENT, "request_id or trace_id is required")
    return {"items": await container.integration_events.query(request_id=request_id, trace_id=trace_id)}


@router.get("/outbox")
async def outbox(container: Annotated[Container, Depends(get_container)]) -> dict:
    """Unsent usage events, read by scripts/check_billing_health.sh (billing spec v1.1 5.4)."""
    return await outbox_backlog(container.sessions)
