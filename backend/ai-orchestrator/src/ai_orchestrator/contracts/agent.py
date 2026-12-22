"""Orchestrator 与 Agent 之间的固定接口（AgentTask / AgentResult）。

Agent 以进程内模块还是独立 worker 运行，都使用这两个格式，部署方式变化不影响 Orchestrator。
"""

from datetime import datetime
from typing import Any
from uuid import UUID

from pydantic import Field

from ai_orchestrator.contracts.common import CamelModel, Citation, Notice, RunStatus, TokenUsage


class AgentRunUsage(CamelModel):
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    tool_calls: int = 0
    latency_ms: int = 0


class AgentResult(CamelModel):
    request_id: UUID
    agent_run_id: UUID
    agent_id: str
    status: RunStatus
    output: dict[str, Any] | None = None  # 符合该 Agent 的 output_schema；FAILED 时为 None
    citations: list[Citation] = Field(default_factory=list)
    notices: list[Notice] = Field(default_factory=list)
    action_ids: list[UUID] = Field(default_factory=list)
    usage: AgentRunUsage = Field(default_factory=AgentRunUsage)


class AgentTask(CamelModel):
    request_id: UUID
    agent_run_id: UUID
    agent_id: str
    instruction: str  # 决策器给这个 Agent 的具体任务说明
    workspace_id: UUID
    user_id: UUID
    username: str | None = None
    trace_id: str
    project_id: UUID
    task_id: UUID | None = None  # 从任务入口发起时的目标任务
    # 决策器指定要交给它的上游结果，例如 Planning 拿到 Risk 的结果；不包含会话历史
    upstream_results: list[AgentResult] = Field(default_factory=list)
    deadline: datetime
