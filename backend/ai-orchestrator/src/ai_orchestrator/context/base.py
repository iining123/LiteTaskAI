"""插件点 context_strategy：Orchestrator 每次回答前拿到的对话上下文，以及回答后更新记忆的机会。

三个方法（记忆系统开发文档第 3 节）：
- build：回答前，读库拼出“笔记 + 最近原文”，按预算裁好；
- trim：意图识别选出模式后，按模式档位的预算再裁一次，纯函数，不读库；
- after_turn：一整轮 COMPLETED 之后在后台执行，不允许抛异常；白板快满时把最早的几轮并进笔记。

Agent 不接收会话历史，只有意图识别、Planner、总结三处使用。
"""

from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime
from typing import TYPE_CHECKING, Any, Literal, Protocol
from uuid import UUID

from ai_orchestrator.core.registry import Registry

if TYPE_CHECKING:
    from redis.asyncio import Redis

    from ai_orchestrator.core.config_models import MemoryConfig
    from ai_orchestrator.model_gateway.gateway import ModelGateway
    from ai_orchestrator.persistence.repositories.condensed import CondensedRepository
    from ai_orchestrator.persistence.repositories.conversations import ConversationsRepository
    from ai_orchestrator.persistence.repositories.memories import MemoriesRepository
    from ai_orchestrator.persistence.repositories.requests import RequestsRepository
    from ai_orchestrator.tracing.integration_events import IntegrationEvents
    from ai_orchestrator.tracing.tracer import Tracer


@dataclass(frozen=True)
class HistoryMessage:
    role: Literal["user", "assistant"]
    content: str
    tokens: int


@dataclass(frozen=True)
class MemoryScope:
    conversation_id: UUID
    user_id: UUID
    workspace_id: UUID
    project_id: UUID
    request_id: UUID  # 本次请求：排除自身消息、追溯、用量归属
    started_at: datetime  # 只看这个时间点之前写入的消息（与原 _load_history 一致）
    trace_id: str | None = None  # 写入对接埋点，trace_request.sh 按它查


@dataclass(frozen=True)
class MemoryContext:
    notes: str | None  # 渲染好的笔记文本；没有笔记为 None
    recent: list[HistoryMessage]  # 还没进笔记的最近原文（按预算装入）
    notes_version: int | None = None
    dropped_messages: int = 0  # 因预算放不下而丢弃的原文条数
    # trim 重新裁剪用：完整的笔记 JSON 和装预算前的全部原文；使用方不读这两项
    notes_doc: dict[str, Any] | None = field(default=None, repr=False)
    candidates: tuple[HistoryMessage, ...] = field(default=(), repr=False)

    @classmethod
    def empty(cls) -> "MemoryContext":
        return cls(None, [])


@dataclass(frozen=True)
class TurnRecord:
    """回答后交给插件的“小结单”。本期不放 Agent 输出（文档 13.1 第 3 项）。"""

    scope: MemoryScope
    mode: str | None  # 意图识别结果；直连 Agent 时为 None
    status: Literal["SUCCEEDED", "PARTIAL"]
    token_budget: int  # 这一轮白板的最终额度（trim 之后的数）；压缩按它判断是否过线


class ContextStrategy(Protocol):
    async def build(self, scope: MemoryScope, token_budget: int) -> MemoryContext: ...

    def trim(self, ctx: MemoryContext, token_budget: int) -> MemoryContext: ...

    async def after_turn(self, turn: TurnRecord) -> None: ...


@dataclass(frozen=True)
class MemoryDeps:
    """container 交给插件的依赖；不需要的实现忽略即可。"""

    messages: "ConversationsRepository"
    memories: "MemoriesRepository"
    requests: "RequestsRepository"  # 读各轮请求的终态（取消/失败）
    models: "ModelGateway"
    tracer: "Tracer"
    config: "MemoryConfig"
    prompt: str | None  # summary 需要；truncate 为 None
    prompt_version: str | None = None  # 提示词文件名，写进追溯
    schema: dict[str, Any] | None = None  # 笔记 JSON Schema；summary 需要
    integration_events: "IntegrationEvents | None" = None
    redis: "Redis | None" = None  # “正在压缩”标记（文档 7.3）；None 时不挂标记也不等待
    condensed: "CondensedRepository | None" = None  # 分段要点（文档 4.3、7.7）；None 时不做分段
    condense_prompt: str | None = None  # prompts/condense.v1.md
    requirements_prompt: str | None = None  # prompts/requirements.v1.md；None 时不即时提炼全局要求


# 构造约定：实现类接收一个 MemoryDeps
context_strategies: Registry[Callable[[MemoryDeps], ContextStrategy]] = Registry("context_strategy")
