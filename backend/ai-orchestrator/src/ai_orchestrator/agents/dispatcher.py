"""按 Agent 配置的 deployment 把任务交给对应的运行方式。Orchestrator 只和这里打交道。"""

from ai_orchestrator.agents.deployment import Deployment
from ai_orchestrator.contracts.agent import AgentResult, AgentTask
from ai_orchestrator.core.config_models import AppConfig


class AgentDispatcher:
    def __init__(self, config: AppConfig, deployments: dict[str, Deployment]) -> None:
        self._config = config
        self._deployments = deployments

    async def run(self, task: AgentTask) -> AgentResult:
        agent = self._config.agents[task.agent_id]
        return await self._deployments[agent.deployment].run(task)
