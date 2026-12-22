from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Header
from sse_starlette.sse import EventSourceResponse

from ai_orchestrator.api.deps import current_user, get_container
from ai_orchestrator.container import Container
from ai_orchestrator.contracts.api import AiRequestView, CreateAiRequest
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.streaming.sse import stream_events

router = APIRouter(prefix="/api/v1/ai/requests", tags=["requests"])

User = Annotated[UserContext, Depends(current_user)]
Deps = Annotated[Container, Depends(get_container)]


@router.post("")
async def create_request(body: CreateAiRequest, user: User, c: Deps):

    request_id = await c.orchestrator.accept(user, body)

    if await c.redis.exists(redis_keys.request_events(request_id)):
        c.tasks.spawn(c.orchestrator.run(request_id), name=f"request-{request_id}")
    return EventSourceResponse(stream_events(c.redis, request_id, None))


@router.get("/{request_id}/events")
async def resume_events(
    request_id: UUID, user: User, c: Deps, last_event_id: Annotated[int | None, Header()] = None
):

    raise NotImplementedError


@router.get("/{request_id}", response_model=AiRequestView)
async def get_request(request_id: UUID, user: User, c: Deps):
    raise NotImplementedError


@router.post("/{request_id}/cancel", status_code=202)
async def cancel_request(request_id: UUID, user: User, c: Deps):
    await c.orchestrator.cancel(request_id, user)
