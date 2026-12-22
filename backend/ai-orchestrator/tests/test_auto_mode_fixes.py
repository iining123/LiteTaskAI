"""Auto-mode fixes found in live testing: user intent must reach agents, and planner/intent replies get one chance to recover."""

import json
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.context.base import MemoryContext
from ai_orchestrator.core.errors import AiError
from ai_orchestrator.model_gateway.types import ModelCallMeta, ModelReply
from ai_orchestrator.orchestration.intent import IntentClassifier, match_mode
from ai_orchestrator.orchestration.orchestrator import estimate_tokens
from ai_orchestrator.orchestration.planners.base import (
    ActionReview,
    AgentDispatch,
    HeldAction,
    PlannerDecision,
    PlannerState,
)
from ai_orchestrator.orchestration.planners.llm_planner import LlmPlanner, parse_decision, plan_problem
from tests.test_p1_orchestration import body, setup  # noqa: F401  (pytest fixture)

MODES = ["CHAT", "RISK_ANALYSIS", "TASK_BREAKDOWN"]


def meta():
    return ModelCallMeta(uuid4(), uuid4(), uuid4(), uuid4())


# ---------- user intent reaches the agent ----------


async def test_auto_mode_agent_sees_the_users_own_words(setup):
    s = setup
    s.o._planner.decide = AsyncMock(side_effect=[
        PlannerDecision(dispatch=[AgentDispatch("planning", "Suggest how to split the login task")]),
        PlannerDecision(finish=True),
    ])
    request_id = await s.o.accept(s.user, body())
    await s.o.run(request_id)
    task = s.o._agents.run.call_args.args[0]
    assert task.instruction.startswith("Suggest how to split the login task")
    assert "Original user request (verbatim, for reference only):\nCheck project risks" in task.instruction


async def test_direct_mode_instruction_is_still_exactly_the_user_message(setup):
    s = setup
    request_id = await s.o.accept(s.user, body(agent_id="planning"))
    await s.o.run(request_id)
    assert s.o._agents.run.call_args.args[0].instruction == "Check project risks"


# ---------- intent classification ----------


@pytest.mark.parametrize("reply,expected", [
    ("TASK_BREAKDOWN", "TASK_BREAKDOWN"),
    ("TASK_BREAKDOWN.", "TASK_BREAKDOWN"),
    ("`risk_analysis`", "RISK_ANALYSIS"),
    ('"CHAT"\n', "CHAT"),
    ("Mode: TASK_BREAKDOWN", "TASK_BREAKDOWN"),
    ("CHAT or TASK_BREAKDOWN", None),
    ("BREAKDOWN", None),
    (None, None),
])
def test_match_mode_tolerates_wrapping_but_not_ambiguity(reply, expected):
    assert match_mode(reply, MODES) == expected


async def test_unrecognised_intent_still_falls_back_to_chat():
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=ModelReply("fake", "I think breakdown")))
    assert await IntentClassifier(models, "Classify", MODES).classify("x", MemoryContext.empty(), meta()) == "CHAT"


# ---------- planner recovery ----------


def planner_state(*agent_ids, parallel=3):
    agents = [SimpleNamespace(id=a, description=a) for a in agent_ids]
    return PlannerState("TASK_BREAKDOWN", "Split the task", MemoryContext.empty(), agents, [], 1000, 3, parallel)


def reply(decision):
    return ModelReply("fake", json.dumps(decision))


async def test_rejected_plan_is_retried_once_with_the_reason():
    duplicate = {"finish": False, "dispatch": [
        {"agentId": "planning", "instruction": "Task 1"}, {"agentId": "planning", "instruction": "Task 2"},
    ]}
    fixed = {"finish": False, "dispatch": [{"agentId": "planning", "instruction": "Task 1 and Task 2"}]}
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(side_effect=[reply(duplicate), reply(fixed)]))
    decision = await LlmPlanner(models, "JSON").decide(planner_state("planning"), meta())
    assert [(d.agent_id, d.instruction) for d in decision.dispatch] == [("planning", "Task 1 and Task 2")]
    retry_messages = models.complete.call_args_list[1].args[1]
    assert retry_messages[-2].role == "assistant" and retry_messages[-2].content == json.dumps(duplicate)
    assert "appears more than once" in retry_messages[-1].content


async def test_plan_failing_twice_is_reported_and_logged(caplog):
    bad = ModelReply("fake", json.dumps({"finish": False, "dispatch": [{"agentId": "planning", "instruction": 7}]}))
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=bad))
    with pytest.raises(AiError, match="invalid plan format"):
        await LlmPlanner(models, "JSON").decide(planner_state("planning"), meta())
    assert models.complete.await_count == 2
    assert "instruction must be a string" in caplog.text and '"instruction": 7' in caplog.text


async def test_structured_instruction_is_kept_as_text():
    plan = {"finish": False, "dispatch": [{"agentId": "planning", "instruction": {"task1": "A", "task2": "B"}}]}
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=reply(plan)))
    decision = await LlmPlanner(models, "JSON").decide(planner_state("planning"), meta())
    assert json.loads(decision.dispatch[0].instruction) == {"task1": "A", "task2": "B"}
    assert models.complete.await_count == 1


async def test_non_uuid_result_reference_is_explained_on_retry():
    plan = {"finish": False, "dispatch": [{"agentId": "planning", "instruction": "x", "useResultsOf": ["Task 1"]}]}
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=reply(plan)))
    with pytest.raises(AiError):
        await LlmPlanner(models, "JSON").decide(planner_state("planning"), meta())
    assert "agentRunId UUIDs" in models.complete.call_args_list[1].args[1][-1].content


# ---------- token estimate ----------


@pytest.mark.parametrize("text,expected", [("", 0), ("abcd", 1), ("abcde", 2), ("项目风险", 4), ("风险 risk", 4)])
def test_estimate_tokens_counts_cjk_and_latin_differently(text, expected):
    assert estimate_tokens(text) == expected


# ---------- write-action review rules (enforced by code) ----------


def review_state(*, held=1, steps=3, write_left=2):
    agents = [SimpleNamespace(id=a, description=a) for a in ("planning", "knowledge")]
    actions = [HeldAction(uuid4(), "planning", uuid4(), "create_task", f"Task {i}", {}) for i in range(held)]
    return PlannerState("TASK_BREAKDOWN", "Split", MemoryContext.empty(), agents, [], 1000, steps, 3,
                        actions, frozenset({"planning"}), write_left)


@pytest.mark.parametrize("make,problem", [
    (lambda st: PlannerDecision(finish=True), "must all be reviewed before finishing"),
    (lambda st: PlannerDecision([AgentDispatch("knowledge", "Check")]), None),  # may defer review
    (lambda st: PlannerDecision(finish=True, reviews=[ActionReview(st.held_actions[0].action_id, "WITHDRAW")]),
     "needs a reason"),
    (lambda st: PlannerDecision(finish=True, reviews=[ActionReview(uuid4(), "KEEP")]), "does not match"),
    (lambda st: PlannerDecision(finish=True, reviews=[ActionReview(st.held_actions[0].action_id, "KEEP")] * 2),
     "more than once"),
])
def test_review_rules(make, problem):
    state = review_state()
    found = plan_problem(make(state), state)
    assert (found is None) if problem is None else (problem in found)


def test_last_step_requires_every_review_and_forbids_write_agents():
    state = review_state(steps=1)
    keep = [ActionReview(state.held_actions[0].action_id, "KEEP")]
    assert "the last step" in plan_problem(PlannerDecision([AgentDispatch("knowledge", "x")]), state)
    assert "cannot be dispatched on the last step" in plan_problem(
        PlannerDecision([AgentDispatch("planning", "x")], reviews=keep), state)
    assert plan_problem(PlannerDecision(finish=True, reviews=keep), state) is None


def test_rework_limit_is_enforced():
    state = review_state(held=0, write_left=0)
    assert "no rework left" in plan_problem(PlannerDecision([AgentDispatch("planning", "x")]), state)


def test_reviews_are_parsed_and_malformed_ones_rejected():
    action_id = uuid4()
    decision = parse_decision(json.dumps({"finish": True, "dispatch": [], "reviews": [
        {"actionId": str(action_id), "decision": "WITHDRAW", "reason": "duplicate"}]}))
    assert decision.reviews == [ActionReview(action_id, "WITHDRAW", "duplicate")]
    for bad in ({"actionId": "x", "decision": "KEEP"}, {"actionId": str(action_id), "decision": "MAYBE"}):
        with pytest.raises(Exception, match="reviews"):
            parse_decision(json.dumps({"finish": True, "dispatch": [], "reviews": [bad]}))
