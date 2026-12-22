"""插件点 approver_policy：决定谁有权确认一个写操作、以谁的身份执行。

Demo A 只实现 SELF。以后按角色审批时新增一个实现（例如 PROJECT_ADMIN），
角色在确认时实时查询，并新增“待我审批”列表接口和页面。
"""

from collections.abc import Callable
from dataclasses import dataclass
from typing import Protocol
from uuid import UUID

from ai_orchestrator.core.registry import Registry
from ai_orchestrator.identity.base import UserContext


@dataclass(frozen=True)
class ApproverAssignment:
    approver_user_id: UUID | None  # 指定到人；为 None 时按 required_role 由符合条件的人确认
    required_role: str | None = None


@dataclass(frozen=True)
class ProposalRef:
    action_id: UUID
    initiator_user_id: UUID
    project_id: UUID
    approver_user_id: UUID | None
    required_role: str | None


class ApproverPolicy(Protocol):
    def assign(self, initiator: UserContext, project_id: UUID) -> ApproverAssignment:
        """生成待确认动作时调用。"""
        ...

    async def can_confirm(self, proposal: ProposalRef, caller: UserContext) -> bool:
        """调用 confirm 接口时调用，必须在此刻实时判断。"""
        ...


# 构造约定：实现类无参数构造
approver_policies: Registry[Callable[[], ApproverPolicy]] = Registry("approver_policy")
