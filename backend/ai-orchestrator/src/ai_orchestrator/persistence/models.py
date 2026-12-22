"""litetask_ai 库的 8 张表（文档 7.1，另加 ai_request_transitions 状态流水、ai_trace_steps 过程追溯、
ai_trace_verdicts 人工判定、integration_events 对接埋点、conversation_memories 对话笔记和
condensed_messages 分段要点）。

预留原则：每张表都带 workspace_id；每张业务表都有 extra（JSONB），以后加字段可以先放这里。
usage_records.dimensions 用于以后新增的用量指标，不改表结构。
"""

import uuid
from datetime import datetime
from typing import Any

from sqlalchemy import (
    BigInteger,
    CheckConstraint,
    DateTime,
    ForeignKey,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
    func,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


class Base(DeclarativeBase):
    pass


def _pk() -> Mapped[uuid.UUID]:
    return mapped_column(primary_key=True, default=uuid.uuid4)


def _created_at() -> Mapped[datetime]:
    return mapped_column(DateTime(timezone=True), server_default=func.now())


def _extra() -> Mapped[dict[str, Any]]:
    return mapped_column(JSONB, default=dict, server_default="{}")


class Conversation(Base):
    __tablename__ = "conversations"
    __table_args__ = (Index("ix_conversations_user_project", "user_id", "project_id", "last_message_at"),)

    id: Mapped[uuid.UUID] = _pk()
    user_id: Mapped[uuid.UUID]
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    title: Mapped[str] = mapped_column(String(200))
    created_at: Mapped[datetime] = _created_at()
    last_message_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())
    extra: Mapped[dict[str, Any]] = _extra()


class Message(Base):
    __tablename__ = "messages"
    __table_args__ = (
        Index("ix_messages_conversation", "conversation_id", "created_at"),
        Index("ix_messages_request", "request_id"),  # The question shown in the usage request list
    )

    id: Mapped[uuid.UUID] = _pk()
    conversation_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("conversations.id"))
    workspace_id: Mapped[uuid.UUID]
    request_id: Mapped[uuid.UUID | None]
    role: Mapped[str] = mapped_column(String(20))  # USER / ASSISTANT / ACTION_RESULT
    content: Mapped[str] = mapped_column(Text)
    tokens: Mapped[int] = mapped_column(Integer, default=0)  # 供上下文截断使用
    created_at: Mapped[datetime] = _created_at()
    extra: Mapped[dict[str, Any]] = _extra()


class ConversationMemory(Base):
    """对话笔记（记忆系统开发文档第 4 节）：每个对话最多一行，是可以从 messages 重建的派生数据。

    游标 (covered_until_at, covered_until_id) 是“笔记已经覆盖到哪条消息”；version 每次成功更新 +1，
    更新时按 version 比较后写入，防止并发覆盖。
    """

    __tablename__ = "conversation_memories"

    conversation_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("conversations.id"), primary_key=True)
    # 冗余保存，读取时核对归属
    user_id: Mapped[uuid.UUID]
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    notes: Mapped[dict[str, Any]] = mapped_column(JSONB)
    notes_tokens: Mapped[int] = mapped_column(Integer, default=0)
    covered_until_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    covered_until_id: Mapped[uuid.UUID | None]
    version: Mapped[int] = mapped_column(Integer, default=0)
    schema_version: Mapped[int] = mapped_column(Integer, default=1)
    failure_count: Mapped[int] = mapped_column(Integer, default=0)
    last_error: Mapped[str | None] = mapped_column(Text)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), server_default=func.now())


class CondensedMessage(Base):
    """一条过长消息的分段要点版（记忆系统开发文档 4.3、7.7）。原文仍在 messages，这里只是派生数据。"""

    __tablename__ = "condensed_messages"

    message_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("messages.id"), primary_key=True)
    conversation_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("conversations.id"))
    # 冗余保存，读取时核对归属
    user_id: Mapped[uuid.UUID]
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    content: Mapped[str] = mapped_column(Text)
    tokens: Mapped[int] = mapped_column(Integer)
    segments: Mapped[int] = mapped_column(Integer)
    created_at: Mapped[datetime] = _created_at()


class AiRequest(Base):
    __tablename__ = "ai_requests"
    __table_args__ = (
        UniqueConstraint("user_id", "client_request_id", name="uq_ai_requests_client_request"),
        Index("ix_ai_requests_user_started", "user_id", "started_at"),
        Index("ix_ai_requests_workspace_started", "workspace_id", "started_at"),
    )

    id: Mapped[uuid.UUID] = _pk()
    client_request_id: Mapped[uuid.UUID]
    user_id: Mapped[uuid.UUID]
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    conversation_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("conversations.id"))
    task_id: Mapped[uuid.UUID | None]  # 从任务入口发起时的目标任务
    requested_agent_id: Mapped[str | None] = mapped_column(String(64))  # 直接模式指定的 Agent；自动模式为空
    mode: Mapped[str | None] = mapped_column(String(40))  # 自动模式下意图识别的结果；直接模式为空
    state: Mapped[str] = mapped_column(String(20))  # RequestState
    status: Mapped[str | None] = mapped_column(String(20))  # SUCCEEDED / PARTIAL / FAILED / CANCELLED
    reservation_id: Mapped[str | None] = mapped_column(String(100))
    budget: Mapped[dict[str, Any]] = mapped_column(JSONB, default=dict)
    result: Mapped[dict[str, Any] | None] = mapped_column(JSONB)
    error_code: Mapped[int | None]
    started_at: Mapped[datetime] = _created_at()
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    # 租约：RUNNING/SYNTHESIZING 期间由 owner 实例定时刷新 heartbeat_at，超时由清理任务判为失败
    owner: Mapped[str | None] = mapped_column(String(100))
    heartbeat_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    extra: Mapped[dict[str, Any]] = _extra()


class RequestTransition(Base):
    """请求状态的过站记录：每次状态变化一行，与状态更新在同一事务中写入。"""

    __tablename__ = "ai_request_transitions"
    __table_args__ = (Index("ix_request_transitions_request", "request_id", "id"),)

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    from_state: Mapped[str | None] = mapped_column(String(20))  # 创建请求时为空
    to_state: Mapped[str] = mapped_column(String(20))
    reason: Mapped[str] = mapped_column(String(200))
    actor: Mapped[str] = mapped_column(String(100))  # 执行这次变化的服务实例
    created_at: Mapped[datetime] = _created_at()


class AgentRun(Base):
    __tablename__ = "agent_runs"
    __table_args__ = (Index("ix_agent_runs_request", "request_id"),)

    id: Mapped[uuid.UUID] = _pk()
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    workspace_id: Mapped[uuid.UUID]
    agent_id: Mapped[str] = mapped_column(String(64))
    prompt_version: Mapped[str] = mapped_column(String(200))  # prompt 文件名，带版本号
    status: Mapped[str] = mapped_column(String(20))
    output: Mapped[dict[str, Any] | None] = mapped_column(JSONB)
    started_at: Mapped[datetime] = _created_at()
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    extra: Mapped[dict[str, Any]] = _extra()


class UsageRecord(Base):
    """每次模型调用或 Tool 调用一行。用量的唯一数据源：看板和 Billing 都从这里取。"""

    __tablename__ = "usage_records"
    __table_args__ = (
        Index("ix_usage_request", "request_id"),
        Index("ix_usage_workspace_time", "workspace_id", "created_at"),
    )

    id: Mapped[uuid.UUID] = _pk()
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    agent_run_id: Mapped[uuid.UUID | None]
    user_id: Mapped[uuid.UUID]
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    kind: Mapped[str] = mapped_column(String(10))  # MODEL / TOOL
    agent_id: Mapped[str | None] = mapped_column(String(64))
    model: Mapped[str | None] = mapped_column(String(100))
    provider: Mapped[str | None] = mapped_column(String(50))
    tool_id: Mapped[str | None] = mapped_column(String(64))
    input_cache_hit_tokens: Mapped[int] = mapped_column(Integer, default=0)
    input_cache_miss_tokens: Mapped[int] = mapped_column(Integer, default=0)
    output_tokens: Mapped[int] = mapped_column(Integer, default=0)
    reasoning_tokens: Mapped[int] = mapped_column(Integer, default=0)
    latency_ms: Mapped[int]
    status: Mapped[str] = mapped_column(String(20))
    error_code: Mapped[str | None] = mapped_column(String(50))
    dimensions: Mapped[dict[str, Any]] = mapped_column(JSONB, default=dict, server_default="{}")
    # 产生这条用量的追溯步骤；追溯按保留期清理后置空，用量本身长期保留
    trace_step_id: Mapped[int | None] = mapped_column(ForeignKey("ai_trace_steps.id", ondelete="SET NULL"))
    created_at: Mapped[datetime] = _created_at()


class ActionProposalRow(Base):
    __tablename__ = "action_proposals"
    __table_args__ = (
        Index("ix_actions_request", "request_id"),
        Index("ix_actions_approver_status", "approver_user_id", "status"),
    )

    id: Mapped[uuid.UUID] = _pk()
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    user_id: Mapped[uuid.UUID]  # 发起人
    workspace_id: Mapped[uuid.UUID]
    project_id: Mapped[uuid.UUID]
    tool_id: Mapped[str] = mapped_column(String(64))
    args: Mapped[dict[str, Any]] = mapped_column(JSONB)
    args_hash: Mapped[str] = mapped_column(String(64))
    summary: Mapped[str] = mapped_column(Text)
    # HELD（待复核，用户看不到）→ PROPOSED（待用户确认）→ EXECUTING → EXECUTED | FAILED，
    # 旁路 WITHDRAWN（复核撤回或请求失败/取消）/ REJECTED / EXPIRED
    status: Mapped[str] = mapped_column(String(20))
    confirm_by: Mapped[str] = mapped_column(String(40))
    approver_user_id: Mapped[uuid.UUID | None]
    required_role: Mapped[str | None] = mapped_column(String(40))
    approved_by: Mapped[uuid.UUID | None]
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    executed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    result: Mapped[dict[str, Any] | None] = mapped_column(JSONB)
    error_code: Mapped[str | None] = mapped_column(String(50))
    error_message: Mapped[str | None] = mapped_column(Text)  # FAILED 的错误或 WITHDRAWN 的撤回原因
    created_at: Mapped[datetime] = _created_at()
    extra: Mapped[dict[str, Any]] = _extra()


class TraceStep(Base):
    """请求实际走过的每一步：意图、规划、Agent、模型调用、工具调用、汇总、确认执行。

    Agent 的路径每次不同，所以不预设步骤，而是每发生一步记一行，用 parent_id 挂在引起它的步骤下面。
    id 递增，同一请求内按 id 排序就是发生顺序。开始时插入，结束时补上输出和状态：
    服务中途退出时，停在哪一步也看得到。
    """

    __tablename__ = "ai_trace_steps"
    __table_args__ = (Index("ix_trace_steps_request", "request_id", "id"),)

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    parent_id: Mapped[int | None] = mapped_column(ForeignKey("ai_trace_steps.id", ondelete="CASCADE"))
    # INTENT / PLAN / AGENT / MODEL_CALL / TOOL_CALL / SYNTHESIS / ACTION_CONFIRM / ACTION_REJECT
    kind: Mapped[str] = mapped_column(String(20))
    name: Mapped[str] = mapped_column(String(100))  # 模型角色、Agent ID 或 Tool ID
    round: Mapped[int | None]  # planner 第几轮
    agent_run_id: Mapped[uuid.UUID | None]
    prompt_version: Mapped[str | None] = mapped_column(String(200))
    model: Mapped[str | None] = mapped_column(String(100))
    input: Mapped[dict[str, Any] | None] = mapped_column(JSONB)
    output: Mapped[dict[str, Any] | None] = mapped_column(JSONB)
    # RUNNING → SUCCEEDED / PARTIAL / FAILED / CANCELLED；模型输出没通过检查为 REJECTED
    status: Mapped[str] = mapped_column(String(20))
    error: Mapped[str | None] = mapped_column(Text)
    started_at: Mapped[datetime] = _created_at()
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))


class TraceVerdict(Base):
    """验收时工程师对一个请求（step_id 为空）或其中一步的判定，用于按环节统计准确率。"""

    __tablename__ = "ai_trace_verdicts"
    __table_args__ = (Index("ix_trace_verdicts_request", "request_id"),)

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    request_id: Mapped[uuid.UUID] = mapped_column(ForeignKey("ai_requests.id"))
    step_id: Mapped[int | None] = mapped_column(ForeignKey("ai_trace_steps.id"))
    verdict: Mapped[str] = mapped_column(String(10))  # CORRECT / PARTIAL / WRONG
    error_type: Mapped[str | None] = mapped_column(String(50))  # 分类等验收标准定下来再固定
    note: Mapped[str | None] = mapped_column(Text)
    reviewer: Mapped[str] = mapped_column(String(100))
    created_at: Mapped[datetime] = _created_at()


class OutboxEvent(Base):
    __tablename__ = "outbox"
    __table_args__ = (
        Index("ix_outbox_pending", "published_at", "id"),
        # 同一事件只写一次：终态副作用重跑时不会产生第二条
        UniqueConstraint("event_type", "message_id", name="uq_outbox_event_message"),
    )

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    event_type: Mapped[str] = mapped_column(String(100))  # 即 routing key，如 ai.usage.recorded
    message_id: Mapped[str] = mapped_column(String(100))  # 下游幂等键，如 requestId
    payload: Mapped[dict[str, Any]] = mapped_column(JSONB)
    trace_id: Mapped[str | None] = mapped_column(String(100))  # 发送时放进消息头 x-trace-id
    created_at: Mapped[datetime] = _created_at()
    published_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    attempts: Mapped[int] = mapped_column(Integer, default=0)
    # v1.0 per-row backoff; unused since v1.1 (backoff is per relay), kept so old rows stay readable
    next_attempt_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    delivered_via: Mapped[str | None] = mapped_column(String(10))  # MQ / HTTP: which path billing accepted first


class IntegrationEvent(Base):
    """对接埋点（billing 文档第 5 节）：与 billing 库里的同名表结构一致，按 requestId 或 traceId 查一个请求的路径。"""

    __tablename__ = "integration_events"
    __table_args__ = (
        CheckConstraint(
            "outcome IN ('OK', 'DENY', 'FAIL_OPEN', 'CONTRACT_ERROR', 'RETRY', "
            "'DUPLICATE', 'REJECTED', 'MISMATCH', 'ERROR')",
            name="ck_integration_event_outcome",
        ),
        Index("ix_integration_events_request_time", "request_id", "occurred_at"),
        Index("ix_integration_events_trace_time", "trace_id", "occurred_at"),
        Index("ix_integration_events_occurred_at", "occurred_at"),
    )

    id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=True)
    occurred_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    service: Mapped[str] = mapped_column(Text)
    point: Mapped[str] = mapped_column(Text)
    outcome: Mapped[str] = mapped_column(Text)
    request_id: Mapped[uuid.UUID | None]
    reservation_id: Mapped[str | None] = mapped_column(Text)
    workspace_id: Mapped[uuid.UUID | None]
    user_id: Mapped[uuid.UUID | None]
    trace_id: Mapped[str] = mapped_column(Text)
    latency_ms: Mapped[int | None]
    detail: Mapped[dict[str, Any]] = mapped_column(JSONB)
