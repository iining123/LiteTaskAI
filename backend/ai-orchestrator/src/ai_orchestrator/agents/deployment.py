"""插件点 deployment：Agent 在哪里运行。

Demo A 只有 in_process。以后某个 Agent 需要独立扩容时，新增 worker 实现：
把 AgentTask 发到 RabbitMQ 队列 ai.agent.{agentId}.tasks，由同一镜像以 worker 模式消费，
结果按 agentRunId 关联返回。Orchestrator 和前端都不感知。
"""

from collections.abc import Callable
from typing import TYPE_CHECKING, Protocol

from ai_orchestrator.contracts.agent import AgentResult, AgentTask
from ai_orchestrator.core.registry import Registry

if TYPE_CHECKING:
    from ai_orchestrator.agents.runner import AgentRunner


class Deployment(Protocol):
    async def run(self, task: AgentTask) -> AgentResult: ...


# 构造约定：实现类以 runner=AgentRunner 构造
deployments: Registry[Callable[..., Deployment]] = Registry("deployment")


def create_deployment(name: str, *, runner: "AgentRunner") -> Deployment:
    return deployments.get(name)(runner=runner)


@deployments.register("in_process")
class InProcessDeployment:
    def __init__(self, runner: "AgentRunner") -> None:
        self._runner = runner

    async def run(self, task: AgentTask) -> AgentResult:
        return await self._runner.run(task)
