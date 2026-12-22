"""配置文件的结构定义（文档 7.3）。

所有模型都禁止未知字段：拼错的字段名会在启动时报错，而不是被悄悄忽略。
字段里的插件名（connector、outbound_auth、confirm_by 等）只做格式校验，
是否已实现由 config_loader 对照注册表检查。
"""

import re
from pathlib import Path
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

HttpMethod = Literal["GET", "POST", "PUT", "PATCH", "DELETE"]
CitationKind = Literal["TASK", "COMMENT", "DOCUMENT"]

_DURATION = re.compile(r"^(\d+)([smh])$")


def parse_duration_seconds(value: str) -> int:
    """'15m' → 900。配置里的时长统一用 s / m / h 后缀。"""
    match = _DURATION.match(value)
    if not match:
        raise ValueError(f"时长格式应为数字加 s/m/h，例如 15m：{value!r}")
    amount, unit = int(match.group(1)), match.group(2)
    return amount * {"s": 1, "m": 60, "h": 3600}[unit]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


# ---------- services.yaml ----------


class ServiceConfig(Strict):
    name: str
    base_url: str
    outbound_auth: str = "forward_user_headers"
    timeout_ms: int = 5000


# ---------- tools.yaml ----------


class RequestTemplate(Strict):
    service: str
    method: HttpMethod
    path: str
    query: dict[str, Any] = Field(default_factory=dict)
    # 参数中哪些放进请求体；None 表示：POST/PUT/PATCH 时，路径和 query 用剩的参数全部放进请求体
    body_fields: list[str] | None = None


class ResponseMapping(Strict):
    data_path: str = "data"
    keep_fields: list[str] | None = None
    max_items: int = 50
    max_chars: int = 8000


class CitationKindRule(Strict):
    kind: CitationKind
    link: str


class CitationMapping(Strict):
    # 可引用条目在 data 中的位置；为空表示 data 本身（或 data 列表）就是条目
    items_path: str | None = None
    kind: CitationKind
    id: str
    title: str
    link: str
    snippet: str | None = None
    # 一个 Tool 返回多种来源时：按条目里的 kind_field 取值（不区分大小写）选用 kinds 中的类型与链接；
    # 取不到或未登记的值沿用上面的 kind / link
    kind_field: str | None = None
    kinds: dict[str, CitationKindRule] = Field(default_factory=dict)

    @model_validator(mode="after")
    def _check_kinds(self) -> "CitationMapping":
        if self.kinds and not self.kind_field:
            raise ValueError("citation.kinds 需要同时设置 kind_field")
        return self


class ToolConfig(Strict):
    id: str
    type: Literal["READ", "WRITE"]
    description: str
    connector: str = "http"
    request: RequestTemplate
    input_schema: str
    response: ResponseMapping = ResponseMapping()
    citation: CitationMapping | None = None
    display: str
    timeout_ms: int | None = None
    retries: int | None = None
    max_calls_per_run: int | None = Field(default=None, ge=1)
    # 只对 WRITE 生效
    confirm_by: str | None = None
    confirm: str | None = None
    editable_fields: list[str] = Field(default_factory=list)
    expires_in: str | None = None
    # 按 workspace 灰度，预留；None 表示全部开放
    enabled_for: list[str] | None = None
    # The Tool consumes model tokens we cannot see (for example ai-service's /ask). Its steps are
    # reported with metered=false unless the response carries a usage field (billing spec 3.2).
    unmetered_usage: bool = False

    @model_validator(mode="after")
    def _check_write_fields(self) -> "ToolConfig":
        if self.type == "READ":
            if self.confirm_by or self.confirm or self.editable_fields or self.expires_in:
                raise ValueError(f"READ 工具 {self.id} 不能设置确认相关字段")
        else:
            if not self.confirm:
                raise ValueError(f"WRITE 工具 {self.id} 必须提供确认文案 confirm")
            if self.retries:
                raise ValueError(f"WRITE 工具 {self.id} 不允许自动重试")
        if self.expires_in:
            parse_duration_seconds(self.expires_in)
        return self

    @property
    def effective_retries(self) -> int:
        if self.retries is not None:
            return self.retries
        return 1 if self.type == "READ" else 0

    @property
    def effective_confirm_by(self) -> str:
        return self.confirm_by or "SELF"


# ---------- agents.yaml ----------


class AgentLimits(Strict):
    max_tool_calls: int = 8
    max_tokens: int = 20000


class AgentConfig(Strict):
    id: str
    name: str
    icon: str | None = None
    description: str
    prompt: str
    tools: list[str]
    output_schema: str
    model_role: str = "agent"
    limits: AgentLimits = AgentLimits()
    hooks: list[str] = Field(default_factory=list)
    deployment: str = "in_process"
    # 前端用哪个展示组件；没有专用组件时前端自动用通用展示
    renderer: str = "generic"
    max_runs_per_request: int | None = Field(default=None, ge=1)
    enabled: bool = True
    enabled_for: list[str] | None = None


# ---------- modes.yaml ----------


class ModeConfig(Strict):
    id: str
    description: str
    agents: list[str]
    budget_profile: str = "default"


# ---------- models.yaml ----------


class ModelRoleConfig(Strict):
    primary: str
    fallbacks: list[str] = Field(default_factory=list)
    max_output_tokens: int | None = None
    temperature: float | None = None


class ModelPrice(Strict):
    """每百万 token 单价，只用于以后的看板估算，不参与计费。"""

    input_cache_hit: float
    input_cache_miss: float
    output: float
    currency: str = "CNY"


class ModelsConfig(Strict):
    roles: dict[str, ModelRoleConfig]
    prices: dict[str, ModelPrice] = Field(default_factory=dict)


# ---------- budget.yaml ----------


class BudgetProfile(Strict):
    max_tokens: int
    max_steps: int
    max_parallel_agents: int
    max_duration_seconds: int
    history_tokens: int


class BudgetConfig(Strict):
    max_concurrent_requests_per_user: int = 2
    max_concurrent_requests_per_workspace: int = Field(default=10, gt=0)
    billing_hold_tokens: int = Field(default=100000, gt=0)
    profiles: dict[str, BudgetProfile]

    @field_validator("profiles")
    @classmethod
    def _require_default(cls, value: dict[str, BudgetProfile]) -> dict[str, BudgetProfile]:
        if "default" not in value:
            raise ValueError("budget.yaml 必须包含 default 档位")
        return value


# ---------- runtime.yaml ----------


class SystemPrompts(Strict):
    """Orchestrator 自身用到的 prompt，Agent 的 prompt 在 agents.yaml 里各自声明。"""

    intent: str
    planner: str
    synthesis: str
    memory: str | None = None  # 对话笔记压缩；context_strategy 为 summary 时必填
    condense: str | None = None  # 超长消息分段要点（记忆系统文档 7.7）；summary 时必填
    requirements: str | None = None  # 全局要求即时提炼（文档 7.8）；summary 且 extract_requirements 时必填


class MemoryConfig(Strict):
    """对话记忆（记忆系统开发文档 10.1）。只有 context_strategy: summary 用到。"""

    fold_trigger: float = Field(default=0.8, gt=0, le=1)  # 白板超过额度的这个比例才压缩
    fold_target: float = Field(default=0.6, gt=0, le=1)  # 压到额度的这个比例以下
    min_recent_turns: int = Field(default=1, ge=1)  # 最近几轮永不压缩
    hard_limit_tokens: int = Field(default=60000, gt=0)  # 白板硬上限（文档 6 节）
    segment_tokens: int = Field(default=8000, gt=0)  # 分段要点：每段原文大小（文档 7.7）
    segment_overlap_tokens: int = Field(default=200, ge=0)  # 相邻段重叠
    segment_summary_tokens: int = Field(default=1500, gt=0)  # 每段要点上限
    condense_parallel: int = Field(default=4, gt=0)  # 同时压缩的段数
    extract_requirements: bool = True  # 每轮立即提炼全局要求（文档 7.8）
    wait_seconds: float = Field(default=60, ge=0)  # 回答前最多等正在进行的压缩多久
    breaker_after: int = Field(default=3, gt=0)  # 连续失败几次后暂停自动压缩
    breaker_cooldown_seconds: int = Field(default=600, ge=0)  # 暂停多久
    notes_max_tokens: int = Field(default=3000, gt=0)  # 笔记上限；压缩时为新笔记预留这么多
    notes_share: float = Field(default=0.35, gt=0, le=1)  # 笔记最多占白板额度的比例
    max_fold_messages: int = Field(default=200, gt=0)  # 一次最多读取的未覆盖消息数
    repairs: int = Field(default=2, ge=0)  # 不合格时最多重写几次
    timeout_seconds: int = Field(default=60, gt=0)  # 一次压缩的总超时，也是标记的过期时间
    failure_warn_after: int = Field(default=3, gt=0)  # 连续失败几次记警告
    model_role: str = "memory"
    notes_schema: str = "schemas/memory_notes.v1.json"
    # 长度上限（文档 5.2）
    max_requirements: int = Field(default=20, gt=0)
    max_requirement_chars: int = Field(default=200, gt=0)
    max_topics: int = Field(default=15, gt=0)
    max_title_chars: int = Field(default=80, gt=0)
    max_text_chars: int = Field(default=300, gt=0)

    @model_validator(mode="after")
    def _target_below_trigger(self) -> "MemoryConfig":
        if self.fold_target >= self.fold_trigger:
            raise ValueError("memory.fold_target must be below memory.fold_trigger")
        return self


class RuntimeConfig(Strict):
    """全局插件选择。换实现只改这里。"""

    prompts: SystemPrompts
    # 额外加载的插件模块（例如挂载进来的外部插件包），加载后才能在配置里按名字引用
    plugin_modules: list[str] = Field(default_factory=list)
    identity_provider: str = "gateway_headers"
    planner: str = "llm"
    context_strategy: str = "truncate"
    memory: MemoryConfig = MemoryConfig()
    billing: str = "noop"
    billing_capability: str = "AI_REQUEST"
    action_default_expires_in: str = "15m"
    tool_result_as_data_notice: bool = True
    # 请求租约：运行中的请求每隔 heartbeat 秒续约；超过 stale_after 秒没续约，清理任务把它判为失败
    request_heartbeat_seconds: int = Field(default=10, gt=0)
    request_stale_after_seconds: int = Field(default=60, gt=0)
    stale_sweep_interval_seconds: int = Field(default=30, gt=0)
    # 复核撤回写操作后，能写的 Agent 最多再被派几次（返工）；返工后仍冲突的写操作撤回，不给用户
    write_agent_reworks: int = Field(default=1, ge=0)
    # 过程追溯（含工具返回的业务数据）保留多少天；有人工判定的请求是验收依据，不清理
    trace_retention_days: int = Field(default=90, gt=0)

    @model_validator(mode="after")
    def _lease_outlives_heartbeat(self) -> "RuntimeConfig":
        # A single late heartbeat must not get a healthy request failed by the sweeper.
        if self.request_stale_after_seconds < 2 * self.request_heartbeat_seconds:
            raise ValueError("request_stale_after_seconds must be at least twice request_heartbeat_seconds")
        return self


# ---------- 汇总 ----------


class AppConfig(Strict):
    model_config = ConfigDict(extra="forbid", frozen=True, arbitrary_types_allowed=True)

    config_dir: Path
    runtime: RuntimeConfig
    services: dict[str, ServiceConfig]
    tools: dict[str, ToolConfig]
    agents: dict[str, AgentConfig]
    modes: dict[str, ModeConfig]
    models: ModelsConfig
    budget: BudgetConfig
    # 已加载的 JSON Schema 和 prompt，按配置中的相对路径索引
    schemas: dict[str, dict[str, Any]]
    prompts: dict[str, str]

    def can_write(self, agent_id: str) -> bool:
        """Whether the agent has any WRITE tool, i.e. can produce actions that need review."""
        return any(self.tools[tool].type == "WRITE" for tool in self.agents[agent_id].tools)
