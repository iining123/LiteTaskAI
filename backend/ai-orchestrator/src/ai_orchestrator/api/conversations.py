"""The caller's own conversations and their messages; nobody sees another user's conversations."""

from datetime import datetime
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Query

from ai_orchestrator.api.deps import current_user, get_container
from ai_orchestrator.container import Container
from ai_orchestrator.contracts.api import ConversationView, MessageView
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext

router = APIRouter(prefix="/api/v1/ai/conversations", tags=["conversations"])

User = Annotated[UserContext, Depends(current_user)]
Deps = Annotated[Container, Depends(get_container)]
DISPLAY_ROLES = ("USER", "ASSISTANT", "ACTION_RESULT")


@router.get("", response_model=list[ConversationView])
async def list_conversations(
    project_id: UUID,
    user: User,
    c: Deps,
    limit: Annotated[int, Query(ge=1, le=100)] = 50,
    before: Annotated[datetime | None, Query(description="lastMessageAt of the previous page's last item")] = None,
):
    """Newest first. Access to the project is checked on every call: a member who left sees nothing."""
    access = await c.project_access.require(user, project_id)
    rows = await c.repos.conversations.list_for_user(
        user.user_id, project_id, limit, workspace_id=access.workspace_id, before=before,
    )
    return [
        ConversationView(
            conversation_id=row.id, project_id=row.project_id, title=row.title, last_message_at=row.last_message_at,
        )
        for row in rows
    ]


@router.get("/{conversation_id}/messages", response_model=list[MessageView])
async def list_messages(
    conversation_id: UUID,
    user: User,
    c: Deps,
    limit: Annotated[int, Query(ge=1, le=200)] = 100,
    before: Annotated[datetime | None, Query(description="createdAt of the oldest message already shown")] = None,
):
    """Oldest first within the page; before pages back to older messages."""
    conversation = await c.repos.conversations.get(conversation_id)
    if conversation is None or conversation.user_id != user.user_id:
        raise AiError(ErrorCode.NOT_FOUND, "Conversation not found")
    access = await c.project_access.require(user, conversation.project_id)
    if access.workspace_id != conversation.workspace_id:
        raise AiError(ErrorCode.NOT_FOUND, "Conversation not found")
    rows = await c.repos.conversations.list_messages(conversation_id, limit=limit, before=before)
    snapshots = await c.repos.conversations.execution_history({row.request_id for row in rows if row.request_id})
    for snapshot in snapshots.values():
        for citation in snapshot["citations"]:
            if citation.get("kind") == "DOCUMENT" and citation.get("refId"):
                citation["link"] = f"/projects/{conversation.project_id}/documents/{citation['refId']}"
        snippets = {source.get("citationId"): source.get("snippet")
                    for run in snapshot["agents"] for source in (run.get("output") or {}).get("sources", [])
                    if isinstance(source, dict)}
        for citation in snapshot["citations"]:
            if snippets.get(citation.get("id")):
                citation["snippet"] = snippets[citation["id"]]
        for agent in snapshot["agents"]:
            config = c.config.agents.get(agent["agentId"])
            agent.update(title=config.name if config else agent["agentId"],
                         icon=config.icon if config else None,
                         renderer=config.renderer if config else "generic")
        for action in snapshot["actions"]:
            tool_config = c.config.tools.get(action["toolId"])
            action["editableFields"] = tool_config.editable_fields if tool_config else []
    return [
        MessageView(
            message_id=row.id, role=row.role, content=row.content, request_id=row.request_id,  # type: ignore[arg-type]
            created_at=row.created_at,
            execution=snapshots.get(row.request_id) if row.role == "USER" and row.request_id else None,
        )
        for row in rows
        if row.role in DISPLAY_ROLES
    ]


@router.delete("/{conversation_id}", status_code=204)
async def delete_conversation(conversation_id: UUID, user: User, c: Deps):
    conversation = await c.repos.conversations.get(conversation_id)
    if conversation is None or conversation.user_id != user.user_id:
        raise AiError(ErrorCode.NOT_FOUND, "Conversation not found")
    access = await c.project_access.require(user, conversation.project_id)
    await c.repos.conversations.hide(conversation_id, user.user_id, access.workspace_id)
