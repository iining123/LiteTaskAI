"""插件点 agent_hook：在通用执行器前后插入确定性逻辑，例如风险规则的预计算或输出修正。"""

from collections.abc import Callable
from typing import Protocol

from ai_orchestrator.contracts.agent import AgentResult, AgentTask
from ai_orchestrator.core.registry import Registry


class AgentHook(Protocol):
    async def before(self, task: AgentTask) -> AgentTask: ...

    async def after(self, task: AgentTask, result: AgentResult) -> AgentResult: ...


# 构造约定：实现类无参数构造
agent_hooks: Registry[Callable[[], AgentHook]] = Registry("agent_hook")
