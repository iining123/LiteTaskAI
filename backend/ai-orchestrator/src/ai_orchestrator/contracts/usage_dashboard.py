"""用量统计接口的数据格式（billing 文档 3.4）。

数据来源为 usage_records 表，按请求的 startedAt 归日。estimatedCost 是平台自己的模型成本，这些接口面向用户，一律为 null。
样本在 backend/contracts/fixtures/usage_stats/。
"""

from datetime import date, datetime
from typing import Literal
from uuid import UUID

from pydantic import Field

from ai_orchestrator.contracts.common import CamelModel, TokenUsage

GroupBy = Literal["agent", "model", "tool", "project"]
Scope = Literal["me", "workspace"]


class UsageSummaryView(CamelModel):
    start: date
    end: date
    requests: int = 0  # AI 请求次数
    model_calls: int = 0
    tool_calls: int = 0
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    estimated_cost: float | None = None  # 未配置单价时为 None
    currency: str = "CNY"


class UsagePoint(CamelModel):
    day: date
    requests: int = 0
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    estimated_cost: float | None = None


class UsageTimeseriesView(CamelModel):
    start: date
    end: date
    points: list[UsagePoint] = Field(default_factory=list)  # 每天一个点，无数据的日期也返回 0


class UsageBreakdownItem(CamelModel):
    key: str  # agentId / 模型名 / toolId / projectId
    requests: int = 0
    calls: int = 0
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    estimated_cost: float | None = None


class UsageBreakdownView(CamelModel):
    start: date
    end: date
    group_by: GroupBy
    items: list[UsageBreakdownItem] = Field(default_factory=list)


class UsageRequestItem(CamelModel):
    request_id: UUID
    started_at: datetime
    message_preview: str | None  # The question, at most 80 characters
    mode: str  # Intent result, DIRECT, or AUTO before intent classification
    status: str | None  # Null while the request is still running
    termination_reason: str | None
    tokens: TokenUsage = Field(default_factory=TokenUsage)
    metered: bool = True  # False when at least one step used tokens that were not counted


class UsageRequestsView(CamelModel):
    start: date
    end: date
    page: int
    size: int
    total: int = 0
    items: list[UsageRequestItem] = Field(default_factory=list)
