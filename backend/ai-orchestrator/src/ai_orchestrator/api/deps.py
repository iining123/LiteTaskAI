from fastapi import Request

from ai_orchestrator.container import Container
from ai_orchestrator.core.tracing import trace_id_var
from ai_orchestrator.identity.base import UserContext


def get_container(request: Request) -> Container:
    return request.app.state.container


async def current_user(request: Request) -> UserContext:
    container = get_container(request)
    user = await container.identity.authenticate(request)
    trace_id_var.set(user.trace_id)
    return user
