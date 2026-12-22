"""Review of write actions within one request: held until reviewed, then released or withdrawn.

Write tools only create HELD actions that the user cannot see. While the request runs, the planner
reviews each one (KEEP or WITHDRAW with a reason) and may send a write-capable agent back to rework
withdrawn ones. When analysis ends, unreviewed actions are withdrawn; kept ones are released to the
user only after the answer is saved. So nothing the request proposes can change the data it is
still analysing, and every released action has been reviewed against all agents' findings.

In direct mode there is no planner: the user picked the agent, and its actions are kept unreviewed.
"""

from dataclasses import dataclass, field
from uuid import UUID

from ai_orchestrator.orchestration.planners.base import ActionReview, HeldAction

# Reason recorded when the analysis stops (time or tokens used up, an agent failed) before review.
UNREVIEWED = "Not reviewed: the analysis stopped before this action could be checked"


@dataclass
class WriteReview:
    held: dict[UUID, HeldAction] = field(default_factory=dict)  # awaiting the planner's review
    kept: dict[UUID, HeldAction] = field(default_factory=dict)  # reviewed KEEP; released at the end
    withdrawn: dict[UUID, tuple[HeldAction, str]] = field(default_factory=dict)  # with the reason
    write_dispatches: int = 0  # rounds that included a write-capable agent

    def known(self, action_id: UUID) -> bool:
        return action_id in self.held or action_id in self.kept or action_id in self.withdrawn

    def apply(self, reviews: list[ActionReview]) -> dict[UUID, str]:
        """Record the planner's reviews; returns the actions to withdraw now, with their reasons."""
        to_withdraw: dict[UUID, str] = {}
        for review in reviews:
            action = self.held.pop(review.action_id)
            if review.decision == "KEEP":
                self.kept[review.action_id] = action
            else:
                reason = review.reason or ""
                self.withdrawn[review.action_id] = (action, reason)
                to_withdraw[review.action_id] = reason
        return to_withdraw

    def keep_all(self) -> None:
        self.kept.update(self.held)
        self.held.clear()

    def withdraw_unreviewed(self) -> list[UUID]:
        ids = list(self.held)
        for action_id, action in self.held.items():
            self.withdrawn[action_id] = (action, UNREVIEWED)
        self.held.clear()
        return ids

    def rework_note(self) -> str | None:
        """Appended by code to a write-capable agent's instruction, so the reasons always reach it."""
        if not self.withdrawn:
            return None
        lines = [f"- {action.summary} ({action.tool_id}): {reason}" for action, reason in self.withdrawn.values()]
        return (
            "Review withdrew these previously proposed actions. Do not propose them again unchanged; "
            "address the reasons or leave them out:\n" + "\n".join(lines)
        )

    def outcome(self) -> list[dict]:
        """What the synthesizer tells the user about each action this request proposed."""
        kept = [{"summary": a.summary, "status": "AWAITING_CONFIRMATION"} for a in self.kept.values()]
        withdrawn = [
            {"summary": a.summary, "status": "WITHDRAWN", "reason": reason} for a, reason in self.withdrawn.values()
        ]
        return kept + withdrawn
