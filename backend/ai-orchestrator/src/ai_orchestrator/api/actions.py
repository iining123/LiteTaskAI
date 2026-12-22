from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends

from ai_orchestrator.api.deps import current_user, get_container
from ai_orchestrator.container import Container
from ai_orchestrator.contracts.api import ActionView, ConfirmActionRequest
from ai_orchestrator.identity.base import UserContext

router = APIRouter(prefix="/api/v1/ai/actions", tags=["actions"])

User = Annotated[UserContext, Depends(current_user)]
Deps = Annotated[Container, Depends(get_container)]


@router.post("/{action_id}/confirm", response_model=ActionView)
async def confirm_action(action_id: UUID, body: ConfirmActionRequest, user: User, c: Deps):
    return await c.actions.confirm(action_id, user, body.edited_args)


@router.post("/{action_id}/reject", response_model=ActionView)
async def reject_action(action_id: UUID, user: User, c: Deps):
    return await c.actions.reject(action_id, user)
