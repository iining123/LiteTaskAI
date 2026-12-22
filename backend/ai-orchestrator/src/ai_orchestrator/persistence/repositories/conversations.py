from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from sqlalchemy import and_, func, or_, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.persistence.models import ActionProposalRow, AgentRun, AiRequest, Conversation, Message


class ConversationsRepository:
    def __init__(self, sessions: async_sessionmaker[AsyncSession]) -> None:
        self._sessions = sessions

    async def get(self, conversation_id: UUID) -> Conversation | None:
        async with self._sessions() as session:
            row = await session.get(Conversation, conversation_id)
            return None if row is not None and row.extra.get("historyDeletedAt") else row

    async def create(
        self, *, user_id: UUID, workspace_id: UUID, project_id: UUID, title: str
    ) -> Conversation:
        async with self._sessions() as session:
            async with session.begin():
                conversation = Conversation(
                    user_id=user_id,
                    workspace_id=workspace_id,
                    project_id=project_id,
                    title=title,
                )
                session.add(conversation)
                await session.flush()
            return conversation

    async def list_for_user(
        self,
        user_id: UUID,
        project_id: UUID,
        limit: int = 50,
        *,
        workspace_id: UUID | None = None,
        before: datetime | None = None,
    ) -> list[Conversation]:
        """Order results by last_message_at descending; before pages back from the previous page's last item."""
        conditions = [Conversation.user_id == user_id, Conversation.project_id == project_id,
                      Conversation.extra["historyDeletedAt"].as_string().is_(None)]
        if workspace_id is not None:
            conditions.append(Conversation.workspace_id == workspace_id)
        if before is not None:
            conditions.append(Conversation.last_message_at < before)
        async with self._sessions() as session:
            result = await session.scalars(
                select(Conversation)
                .where(*conditions)
                .order_by(Conversation.last_message_at.desc(), Conversation.id.desc())
                .limit(limit)
            )
            return list(result)

    async def add_message(
        self,
        *,
        conversation_id: UUID,
        workspace_id: UUID,
        role: str,  # USER / ASSISTANT / ACTION_RESULT
        content: str,
        tokens: int,
        request_id: UUID | None = None,
    ) -> Message:
        """Add a message and refresh the conversation's last_message_at."""
        async with self._sessions() as session:
            async with session.begin():
                message = Message(
                    conversation_id=conversation_id,
                    workspace_id=workspace_id,
                    role=role,
                    content=content,
                    tokens=tokens,
                    request_id=request_id,
                )
                session.add(message)
                await session.execute(
                    update(Conversation)
                    .where(Conversation.id == conversation_id)
                    .values(last_message_at=func.now())
                )
                await session.flush()
            return message

    async def recent_messages(self, conversation_id: UUID, limit: int = 50) -> list[Message]:
        """Return the latest limit messages in chronological order for context truncation."""
        async with self._sessions() as session:
            result = await session.scalars(
                select(Message)
                .where(Message.conversation_id == conversation_id)
                .order_by(Message.created_at.desc())
                .limit(limit)
            )
            return list(reversed(list(result)))

    async def messages_after(
        self,
        conversation_id: UUID,
        cursor: Any | None,
        *,
        before: datetime | None = None,
        limit: int = 200,
        newest: bool = False,
    ) -> list[Message]:
        """Messages after the cursor (a memories.Cursor; None means from the start), oldest first.

        Ordered by (created_at, id) so the cursor is exact even when timestamps tie. before keeps
        only messages written at or before that time. With more than limit messages, newest picks
        the latest ones (building a prompt) and otherwise the earliest ones (folding into notes).
        """
        conditions: list[Any] = [Message.conversation_id == conversation_id]
        if cursor is not None:
            conditions.append(
                or_(
                    Message.created_at > cursor.created_at,
                    and_(Message.created_at == cursor.created_at, Message.id > cursor.message_id),
                )
            )
        if before is not None:
            conditions.append(Message.created_at <= before)
        if newest:
            order = (Message.created_at.desc(), Message.id.desc())
        else:
            order = (Message.created_at.asc(), Message.id.asc())
        async with self._sessions() as session:
            rows = list(await session.scalars(select(Message).where(*conditions).order_by(*order).limit(limit)))
        return list(reversed(rows)) if newest else rows

    async def list_messages(
        self, conversation_id: UUID, *, limit: int = 100, before: datetime | None = None
    ) -> list[Message]:
        """A page of the conversation for display, oldest first; before pages back to older messages."""
        conditions: list[Any] = [Message.conversation_id == conversation_id]
        if before is not None:
            conditions.append(Message.created_at < before)
        async with self._sessions() as session:
            rows = list(await session.scalars(
                select(Message).where(*conditions)
                .order_by(Message.created_at.desc(), Message.id.desc())
                .limit(limit)
            ))
        return list(reversed(rows))

    async def execution_history(self, request_ids: set[UUID]) -> dict[UUID, dict]:
        """Batch load persisted display data, including current (not proposed-time) action states."""
        if not request_ids:
            return {}
        async with self._sessions() as session:
            requests = list(await session.scalars(select(AiRequest).where(AiRequest.id.in_(request_ids))))
            runs = list(await session.scalars(select(AgentRun).where(AgentRun.request_id.in_(request_ids))
                                              .order_by(AgentRun.started_at, AgentRun.id)))
            actions = list(await session.scalars(select(ActionProposalRow)
                .where(ActionProposalRow.request_id.in_(request_ids), ActionProposalRow.status != "HELD")
                .order_by(ActionProposalRow.created_at, ActionProposalRow.id)))
        result = {}
        now = datetime.now(UTC)
        for request in requests:
            saved = request.result or {}
            result[request.id] = {"requestId": str(request.id), "status": request.status or "RUNNING",
                                  "citations": saved.get("citations", []), "agents": [], "actions": []}
        for run in runs:
            if run.request_id in result:
                item: dict[str, Any] = {"agentRunId": str(run.id), "agentId": run.agent_id,
                        "status": run.status, "output": run.output}
                if run.finished_at:
                    item["latencyMs"] = max(0, int((run.finished_at - run.started_at).total_seconds() * 1000))
                result[run.request_id]["agents"].append(item)
        for action in actions:
            if action.request_id in result:
                status = action.status
                if status == "PROPOSED" and action.expires_at <= now:
                    status = "EXPIRED"
                result[action.request_id]["actions"].append({
                    "actionId": str(action.id), "toolId": action.tool_id, "summary": action.summary,
                    "args": action.args, "expiresAt": action.expires_at.isoformat(),
                    "status": status, "result": action.result, "errorMessage": action.error_message,
                })
        return result

    async def hide(self, conversation_id: UUID, user_id: UUID, workspace_id: UUID) -> None:
        """Hide a conversation and revoke its pending cards, preserving tasks and billing records."""
        async with self._sessions() as session, session.begin():
            row = await session.scalar(select(Conversation).where(Conversation.id == conversation_id)
                                       .with_for_update())
            if row is None or row.user_id != user_id or row.workspace_id != workspace_id:
                raise AiError(ErrorCode.NOT_FOUND, "Conversation not found")
            if row.extra.get("historyDeletedAt"):
                return
            request_ids = select(AiRequest.id).where(AiRequest.conversation_id == conversation_id)
            # Lock action rows before checking so a concurrent confirm cannot slip past the delete.
            actions = list(await session.scalars(select(ActionProposalRow)
                .where(ActionProposalRow.request_id.in_(request_ids)).with_for_update()))
            running = await session.scalar(select(AiRequest.id).where(
                AiRequest.conversation_id == conversation_id,
                AiRequest.state.notin_(["COMPLETED", "FAILED", "CANCELLED"])).limit(1))
            if running or any(action.status == "EXECUTING" for action in actions):
                raise AiError(ErrorCode.ACTION_ALREADY_HANDLED,
                              "Wait for the current request or task action to finish before deleting this chat")
            for action in actions:
                if action.status in ("PROPOSED", "HELD"):
                    action.status = "WITHDRAWN"
                    action.error_message = "Conversation deleted"
            row.extra = {**row.extra, "historyDeletedAt": datetime.now(UTC).isoformat()}
