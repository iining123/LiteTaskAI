import json
from uuid import UUID

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.checked import OutputRejected, complete_checked
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply
from ai_orchestrator.orchestration.planners.base import (
    ActionReview,
    AgentDispatch,
    PlannerDecision,
    PlannerState,
    planners,
)

INVALID_FORMAT = "The model returned an invalid plan format"
INVALID_PLAN = "The plan violates the current mode or dependency constraints"
# A rejected plan is sent back to the model once with the reason; a second rejection fails the request.
PLAN_ATTEMPTS = 2


PLAN_FEEDBACK = (
    "Your plan was rejected: {reason}. Return one corrected JSON object only, "
    "following the required format: instruction is a single string, each agentId appears "
    "at most once per round, useResultsOf lists only agentRunId values from results, and reviews "
    "cover heldActions by actionId with decision KEEP or WITHDRAW (WITHDRAW needs a reason)."
)


class PlanRejected(OutputRejected):
    def __init__(self, reason: str, public_message: str) -> None:
        super().__init__(reason)
        self.public_message = public_message


def review_problem(decision: PlannerDecision, state: PlannerState) -> str | None:
    """Rules for reviewing held write actions; code enforces them so the review cannot be skipped."""
    held = {action.action_id for action in state.held_actions}
    seen: set[UUID] = set()
    for review in decision.reviews:
        if review.action_id not in held:
            return f"review for {review.action_id} does not match any heldActions actionId"
        if review.action_id in seen:
            return f"action {review.action_id} is reviewed more than once"
        if review.decision == "WITHDRAW" and not (review.reason or "").strip():
            return f"WITHDRAW of {review.action_id} needs a reason"
        seen.add(review.action_id)
    unreviewed = held - seen
    last_step = state.remaining_steps <= 1
    if unreviewed and (decision.finish or last_step):
        when = "finishing" if decision.finish else "the last step"
        return f"heldActions {sorted(map(str, unreviewed))} must all be reviewed before {when}"
    writers = [item.agent_id for item in decision.dispatch if item.agent_id in state.write_agents]
    if writers and last_step:
        return f"write-capable agent {writers[0]!r} cannot be dispatched on the last step"
    if len(writers) > 1:
        return f"dispatch at most one write-capable agent per round, got {writers}"
    if writers and state.write_dispatches_left <= 0:
        return f"write-capable agent {writers[0]!r} has no rework left"
    return None


def plan_problem(decision: PlannerDecision, state: PlannerState) -> str | None:
    """Return the first rule the decision breaks, or None when it is valid."""
    available = {agent.id for agent in state.available_agents}
    result_ids = {result.agent_run_id for result in state.results}
    problem = review_problem(decision, state)
    if problem is not None:
        return problem
    if decision.finish:
        return "finish is true but dispatch is not empty" if decision.dispatch else None
    if not decision.dispatch:
        return "dispatch is empty while finish is false"
    if len(decision.dispatch) > state.max_parallel_agents:
        return f"dispatch has {len(decision.dispatch)} items; at most {state.max_parallel_agents} allowed"
    seen: set[str] = set()
    for item in decision.dispatch:
        if item.agent_id not in available:
            return f"agentId {item.agent_id!r} is not in availableAgents {sorted(available)}"
        if item.agent_id in seen:
            return f"agentId {item.agent_id!r} appears more than once; merge its work into one instruction"
        if not item.instruction.strip():
            return f"instruction for {item.agent_id!r} is empty"
        unknown = set(item.use_results_of) - result_ids
        if unknown:
            return f"useResultsOf for {item.agent_id!r} references unknown agentRunIds {sorted(map(str, unknown))}"
        seen.add(item.agent_id)
    return None


def validate_decision(decision: PlannerDecision, state: PlannerState) -> None:
    problem = plan_problem(decision, state)
    if problem is not None:
        raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, INVALID_PLAN)


def parse_decision(content: str | None) -> PlannerDecision:
    try:
        data = json.loads(content or "")
    except ValueError as exc:
        raise PlanRejected(f"reply is not valid JSON ({exc})", INVALID_FORMAT) from exc
    if not isinstance(data, dict) or type(data.get("finish")) is not bool:
        raise PlanRejected("finish must be a JSON boolean", INVALID_FORMAT)
    items = data.get("dispatch")
    if not isinstance(items, list):
        raise PlanRejected("dispatch must be a list", INVALID_FORMAT)
    dispatch = []
    for index, item in enumerate(items):
        if not isinstance(item, dict):
            raise PlanRejected(f"dispatch[{index}] must be an object", INVALID_FORMAT)
        agent_id, instruction = item.get("agentId"), item.get("instruction")
        refs = item.get("useResultsOf", [])
        if isinstance(instruction, (dict, list)):
            # Structured instructions are kept losslessly as text rather than rejected.
            instruction = json.dumps(instruction, ensure_ascii=False)
        if not isinstance(agent_id, str):
            raise PlanRejected(f"dispatch[{index}].agentId must be a string", INVALID_FORMAT)
        if not isinstance(instruction, str):
            raise PlanRejected(f"dispatch[{index}].instruction must be a string", INVALID_FORMAT)
        if not isinstance(refs, list) or not all(isinstance(ref, str) for ref in refs):
            raise PlanRejected(f"dispatch[{index}].useResultsOf must be a list of strings", INVALID_FORMAT)
        try:
            ids = [UUID(ref) for ref in refs]
        except ValueError as exc:
            raise PlanRejected(
                f"dispatch[{index}].useResultsOf must contain agentRunId UUIDs from results, got {refs}",
                INVALID_FORMAT,
            ) from exc
        dispatch.append(AgentDispatch(agent_id, instruction, ids))
    return PlannerDecision(dispatch=dispatch, finish=data["finish"], reviews=parse_reviews(data.get("reviews", [])))


def parse_reviews(items: object) -> list[ActionReview]:
    if not isinstance(items, list):
        raise PlanRejected("reviews must be a list", INVALID_FORMAT)
    reviews = []
    for index, item in enumerate(items):
        if not isinstance(item, dict):
            raise PlanRejected(f"reviews[{index}] must be an object", INVALID_FORMAT)
        decision, reason = item.get("decision"), item.get("reason")
        if decision not in ("KEEP", "WITHDRAW"):
            raise PlanRejected(f"reviews[{index}].decision must be KEEP or WITHDRAW", INVALID_FORMAT)
        if reason is not None and not isinstance(reason, str):
            raise PlanRejected(f"reviews[{index}].reason must be a string", INVALID_FORMAT)
        try:
            action_id = UUID(str(item.get("actionId")))
        except ValueError as exc:
            raise PlanRejected(f"reviews[{index}].actionId must be an actionId from heldActions", INVALID_FORMAT) from exc
        reviews.append(ActionReview(action_id, decision, reason))
    return reviews


@planners.register("llm")
class LlmPlanner:
    def __init__(self, model_gateway: ModelGateway, prompt: str) -> None:
        self._models = model_gateway
        self._prompt = prompt

    async def decide(self, state: PlannerState, meta: ModelCallMeta) -> PlannerDecision:
        # What stays the same comes first, what changes comes last: DeepSeek reuses a cached prefix, so the
        # notes and history are only paid in full once per fold, not on every call (memory spec 3.6).
        payload = {
            "conversationNotes": state.memory.notes,
            "history": [{"role": h.role, "content": h.content} for h in state.memory.recent],
            "availableAgents": [
                {"agentId": a.id, "description": a.description, "canWrite": a.id in state.write_agents}
                for a in state.available_agents
            ],
            "mode": state.mode,
            "userMessage": state.user_message,
            "results": [r.model_dump(mode="json", by_alias=True) for r in state.results],
            "heldActions": [
                {
                    "actionId": str(action.action_id),
                    "agentId": action.agent_id,
                    "agentRunId": str(action.agent_run_id),
                    "toolId": action.tool_id,
                    "summary": action.summary,
                    "args": action.args,
                }
                for action in state.held_actions
            ],
            "remainingTokens": state.remaining_tokens,
            "remainingSteps": state.remaining_steps,
            "maxParallelAgents": state.max_parallel_agents,
            "writeDispatchesLeft": state.write_dispatches_left,
        }
        messages = [
            ChatMessage("system", self._prompt),
            ChatMessage("user", json.dumps(payload, ensure_ascii=False)),
        ]

        def check(reply: ModelReply) -> PlannerDecision:
            decision = parse_decision(reply.content)
            problem = plan_problem(decision, state)
            if problem is not None:
                raise PlanRejected(problem, INVALID_PLAN)
            return decision

        checked = await complete_checked(
            self._models, "planner", messages, meta, check,
            repairs=PLAN_ATTEMPTS - 1,
            feedback=lambda reason: PLAN_FEEDBACK.format(reason=reason),
            json_output=True,
        )
        if checked.value is None:
            rejection = checked.rejection
            public = rejection.public_message if isinstance(rejection, PlanRejected) else INVALID_FORMAT
            raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, public) from rejection
        return checked.value
