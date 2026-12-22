"""HTTP 接口的请求与响应体（文档 6.1）。"""

from datetime import datetime
from typing import Any, Literal
from uuid import UUID

from pydantic import Field

from ai_orchestrator.contracts.common import CamelModel, Citation, Notice, RunStatus


class CreateAiRequest(CamelModel):
    client_request_id: UUID
    conversation_id: UUID | None = None
    # 预留：以后支持跨项目（通过 RAG 自动定位项目和资料）；Demo A 只接受 PROJECT，且必须带 projectId
    scope: Literal["PROJECT"] = "PROJECT"
    project_id: UUID
    # 从任务详情、拆解弹窗等入口发起时带上，Agent 以它为分析对象
    task_id: UUID | None = None
    # 指定时跳过意图识别和决策器，直接派给这个 Agent（专门的 AI 按钮使用）；不指定时由编排器自动选择
    agent_id: str | None = None
    message: str = Field(min_length=1, max_length=4000)


class AiRequestView(CamelModel):
    request_id: UUID
    conversation_id: UUID
    status: Literal["RUNNING"] | RunStatus
    answer: str | None = None
    citations: list[Citation] = Field(default_factory=list)
    notices: list[Notice] = Field(default_factory=list)
    action_ids: list[UUID] = Field(default_factory=list)
    started_at: datetime
    finished_at: datetime | None = None


class ConfirmActionRequest(CamelModel):
    # 只能修改该 Tool 配置中 editable_fields 列出的字段，修改后按 schema 整体重新校验
    edited_args: dict[str, Any] | None = None


class ActionView(CamelModel):
    action_id: UUID
    tool_id: str
    summary: str
    status: Literal["PROPOSED", "EXECUTING", "EXECUTED", "FAILED", "REJECTED", "EXPIRED", "WITHDRAWN"]
    result: dict[str, Any] | None = None
    error_message: str | None = None


class ConversationView(CamelModel):
    conversation_id: UUID
    project_id: UUID
    title: str
    last_message_at: datetime


class MessageView(CamelModel):
    message_id: UUID
    role: Literal["USER", "ASSISTANT", "ACTION_RESULT"]
    content: str
    request_id: UUID | None = None
    created_at: datetime
    execution: dict[str, Any] | None = None
