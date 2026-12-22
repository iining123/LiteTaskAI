"""MQ 事件 ai.usage.recorded（billing 文档 3.2）。以后抽成 AI 与 Billing 共用的包。

Billing 按 requestId 幂等去重。只加可选字段，破坏性变更提升 schemaVersion。
样本在 backend/contracts/fixtures/usage_recorded/，tests/test_usage_reporter.py 保证两边一致。
"""

from datetime import datetime
from typing import Any, Literal
from uuid import UUID

from pydantic import Field

from ai_orchestrator.contracts.common import CamelModel, RunStatus, TokenUsage

EXCHANGE = "ai.event.exchange"
ROUTING_KEY = "ai.usage.recorded"
SCHEMA_VERSION = 1


class UsageStep(CamelModel):
    kind: Literal["MODEL", "TOOL"]
    agent_id: str | None = None
    agent_run_id: UUID | None = None
    model: str | None = None
    provider: str | None = None
    tool_id: str | None = None
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    latency_ms: int
    status: str
    dimensions: dict[str, Any] = Field(default_factory=dict)
    metered: bool = True  # False: the step used tokens that were not counted, such as document Q&A
    estimated: bool = False  # True: tokens are an estimate, not the provider's report


class UsageRecorded(CamelModel):
    schema_version: int = SCHEMA_VERSION
    request_id: UUID
    workspace_id: UUID
    user_id: UUID
    reservation_id: str | None = None
    capability: str
    origin: Literal["AI"] = "AI"
    mode: str
    status: RunStatus
    termination_reason: str  # The terminal transition's reason, passed through unchanged (3.2)
    started_at: datetime
    finished_at: datetime
    totals: TokenUsage
    steps: list[UsageStep]
