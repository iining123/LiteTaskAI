"""插件点 planner：Orchestrator 每一步“派发哪些 Agent，还是结束”的决策方式。

planner 同时负责复核写操作卡片：对每张 HELD 卡片表态 KEEP / WITHDRAW，撤回的可以再派能写的 Agent 返工。

LLM 决策、规则路由、二者结合都是这个接口的不同实现，切换只改 runtime.yaml。
"""

from collections.abc import Callable
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Literal, Protocol
from uuid import UUID

from ai_orchestrator.context.base import MemoryContext
from ai_orchestrator.contracts.agent import AgentResult
from ai_orchestrator.core.config_models import AgentConfig
from ai_orchestrator.core.registry import Registry
from ai_orchestrator.model_gateway.types import ModelCallMeta

if TYPE_CHECKING:
    from ai_orchestrator.model_gateway.gateway import ModelGateway


@dataclass
class AgentDispatch:
    agent_id: str
    instruction: str
    # 要交给这个 Agent 的上游结果（取自 PlannerState.results 的 agent_run_id）
    use_results_of: list[UUID] = field(default_factory=list)


@dataclass
class ActionReview:
    """planner 对一张待复核写操作卡片的结论：KEEP 放行给用户确认，WITHDRAW 撤回（必须给原因）。"""

    action_id: UUID
    decision: Literal["KEEP", "WITHDRAW"]
    reason: str | None = None


@dataclass
class PlannerDecision:
    dispatch: list[AgentDispatch] = field(default_factory=list)  # 可以同时派发多个
    finish: bool = False
    reason: str | None = None
    reviews: list[ActionReview] = field(default_factory=list)


@dataclass(frozen=True)
class HeldAction:
    """Agent 提出、尚未复核的写操作卡片（HELD），交给 planner 复核。"""

    action_id: UUID
    agent_id: str
    agent_run_id: UUID
    tool_id: str
    summary: str
    args: dict[str, Any]


@dataclass
class PlannerState:
    mode: str
    user_message: str
    memory: MemoryContext  # 对话笔记 + 最近原文；payload 里分为 conversationNotes 和 history
    available_agents: list[AgentConfig]
    results: list[AgentResult]
    remaining_tokens: int
    remaining_steps: int
    max_parallel_agents: int
    held_actions: list[HeldAction] = field(default_factory=list)  # 还没表态的卡片
    write_agents: frozenset[str] = frozenset()  # 能提写操作的 Agent
    write_dispatches_left: int = 0  # 能写的 Agent 还能被派几次（首次 + 返工）


class Planner(Protocol):
    async def decide(self, state: PlannerState, meta: ModelCallMeta) -> PlannerDecision:
        """meta 用于记录决策时的模型用量；不调用模型的实现（如规则路由）可以忽略。"""
        ...


# 构造约定：实现类以 model_gateway=ModelGateway、prompt=str 构造；不需要模型的实现忽略即可
planners: Registry[Callable[..., Planner]] = Registry("planner")


def create_planner(name: str, *, model_gateway: "ModelGateway", prompt: str) -> Planner:
    return planners.get(name)(model_gateway=model_gateway, prompt=prompt)
