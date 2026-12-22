"""SSE 事件协议（文档 6.2）。

- 每个事件的 SSE id 为请求内递增的 seq，断线续传用 Last-Event-ID。
- 每个事件 data 都带 requestId 和 schemaVersion。
- 新增事件类型或可选字段不提升版本；前端忽略不认识的事件类型。
- 推送的是人能看懂的摘要，不推送模型推理过程和业务 API 原始返回。
"""

from datetime import datetime
from typing import Any, ClassVar
from uuid import UUID

from pydantic import Field

from ai_orchestrator.contracts.common import CamelModel, Citation, Notice, RunStatus, TokenUsage

SCHEMA_VERSION = 1


class SseEvent(CamelModel):
    event: ClassVar[str]
    request_id: UUID
    schema_version: int = SCHEMA_VERSION


class Meta(SseEvent):
    event: ClassVar[str] = "meta"
    conversation_id: UUID
    project_id: UUID
    mode: str


class AgentStarted(SseEvent):
    event: ClassVar[str] = "agent.started"
    agent_run_id: UUID
    agent_id: str
    title: str
    icon: str | None = None
    renderer: str = "generic"


class ToolCalled(SseEvent):
    event: ClassVar[str] = "tool.called"
    agent_run_id: UUID
    tool_id: str
    summary: str


class ToolCompleted(SseEvent):
    event: ClassVar[str] = "tool.completed"
    agent_run_id: UUID
    tool_id: str
    status: str
    latency_ms: int


class AgentProgress(SseEvent):
    event: ClassVar[str] = "agent.progress"
    agent_run_id: UUID
    message: str


class AgentCompleted(SseEvent):
    event: ClassVar[str] = "agent.completed"
    agent_run_id: UUID
    status: RunStatus
    latency_ms: int
    tokens: TokenUsage
    # 给前端专用展示组件（如风险卡）用的结构化输出；通用展示可以忽略
    output: dict[str, Any] | None = None


class SynthesisStarted(SseEvent):
    event: ClassVar[str] = "synthesis.started"


class Answer(SseEvent):
    event: ClassVar[str] = "answer"
    delta: str


class CitationEvent(SseEvent):
    event: ClassVar[str] = "citation"
    citation: Citation


class NoticeEvent(SseEvent):
    event: ClassVar[str] = "notice"
    notice: Notice


class ActionProposal(SseEvent):
    event: ClassVar[str] = "action_proposal"
    action_id: UUID
    tool_id: str
    summary: str
    args: dict[str, Any]
    editable_fields: list[str] = Field(default_factory=list)
    expires_at: datetime


class Done(SseEvent):
    event: ClassVar[str] = "done"
    status: RunStatus
    tokens: TokenUsage


class Error(SseEvent):
    event: ClassVar[str] = "error"
    code: int
    message: str


ALL_EVENTS: tuple[type[SseEvent], ...] = (
    Meta, AgentStarted, ToolCalled, ToolCompleted, AgentProgress, AgentCompleted,
    SynthesisStarted, Answer, CitationEvent, NoticeEvent, ActionProposal, Done, Error,
)
