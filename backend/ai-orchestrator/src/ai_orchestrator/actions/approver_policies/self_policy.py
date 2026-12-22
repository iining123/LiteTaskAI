"""Demo A 实现：发起人本人确认，以本人身份执行，权限与手动操作完全一致。"""

from uuid import UUID

from ai_orchestrator.actions.approver_policies.base import (
    ApproverAssignment,
    ProposalRef,
    approver_policies,
)
from ai_orchestrator.identity.base import UserContext


@approver_policies.register("SELF")
class SelfApprover:
    def assign(self, initiator: UserContext, project_id: UUID) -> ApproverAssignment:
        return ApproverAssignment(approver_user_id=initiator.user_id)

    async def can_confirm(self, proposal: ProposalRef, caller: UserContext) -> bool:
        return caller.user_id == proposal.approver_user_id
