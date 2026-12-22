"""Internal usage lookup for billing's expiry review (billing spec v1.1 3.2b).

GET /internal/v1/usage-events/{requestId} — not routed through the Gateway. 200 with
{"state": "REPORTED" | "RUNNING" | "DISABLED", "event": {...} | null}; 404 when the request is unknown.
"""

from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends

from ai_orchestrator.api.deps import get_container
from ai_orchestrator.container import Container
from ai_orchestrator.core.errors import AiError, ErrorCode

router = APIRouter(prefix="/internal/v1", tags=["internal"])


@router.get("/usage-events/{request_id}")
async def usage_event(container: Annotated[Container, Depends(get_container)], request_id: UUID) -> dict:
    state, event = await container.usage_reporter.lookup(request_id)
    if state == "NOT_FOUND":
        raise AiError(ErrorCode.NOT_FOUND, "No such request")
    return {"state": state, "event": event}
