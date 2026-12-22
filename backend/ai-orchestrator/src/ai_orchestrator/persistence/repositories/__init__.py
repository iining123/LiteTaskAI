"""Data access layer.

Keep SQL in repositories so other modules can use stable interfaces while
storage or caching strategies evolve.
"""

from dataclasses import dataclass

from ai_orchestrator.persistence.repositories.actions import ActionsRepository
from ai_orchestrator.persistence.repositories.agent_runs import AgentRunsRepository
from ai_orchestrator.persistence.repositories.condensed import CondensedRepository
from ai_orchestrator.persistence.repositories.conversations import ConversationsRepository
from ai_orchestrator.persistence.repositories.memories import MemoriesRepository
from ai_orchestrator.persistence.repositories.requests import RequestsRepository
from ai_orchestrator.persistence.repositories.trace import TraceRepository
from ai_orchestrator.persistence.repositories.usage import UsageRepository


@dataclass(frozen=True)
class Repositories:
    requests: RequestsRepository
    conversations: ConversationsRepository
    agent_runs: AgentRunsRepository
    actions: ActionsRepository
    usage: UsageRepository
    trace: TraceRepository
    memories: MemoriesRepository
    condensed: CondensedRepository

    @classmethod
    def create(cls, sessions) -> "Repositories":
        return cls(
            requests=RequestsRepository(sessions),
            conversations=ConversationsRepository(sessions),
            agent_runs=AgentRunsRepository(sessions),
            actions=ActionsRepository(sessions),
            usage=UsageRepository(sessions),
            trace=TraceRepository(sessions),
            memories=MemoriesRepository(sessions),
            condensed=CondensedRepository(sessions),
        )
