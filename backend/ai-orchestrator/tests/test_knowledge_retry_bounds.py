# ruff: noqa: F811
import json
from unittest.mock import AsyncMock

from ai_orchestrator.model_gateway.types import ToolCallRequest
from ai_orchestrator.orchestration.planners.base import AgentDispatch, PlannerDecision
from ai_orchestrator.tools.outcome import ToolError
from tests.test_agent_runner import answer, harness  # noqa: F401
from tests.test_p1_orchestration import body, setup  # noqa: F401


async def test_knowledge_timeout_does_not_query_again_with_rephrased_question(harness):
    h = harness
    h.task = h.task.model_copy(update={"agent_id": "knowledge"})
    h.tools.call.return_value = ToolError("The business service timed out")
    output = {"answer": "Retrieval failed", "found": False, "sources": []}
    h.models.replies = [
        answer(calls=[ToolCallRequest("first", "ask_project_documents", {"question": "checklist"})]),
        answer(calls=[ToolCallRequest("second", "ask_project_documents", {"question": "release checklist"})]),
        answer(json.dumps(output)),
    ]
    result = await h.runner.run(h.task)
    h.tools.call.assert_awaited_once()
    assert result.output == output
    assert "per-run limit" in h.models.calls[-1].messages[-1]["content"]


async def test_knowledge_is_removed_after_one_run_even_if_no_evidence(setup):
    s = setup
    s.o._intent.classify = AsyncMock(return_value="CHAT")
    async def decide(state, meta):
        if not state.results:
            assert "knowledge" in {a.id for a in state.available_agents}
            return PlannerDecision(dispatch=[AgentDispatch("knowledge", "Find checklist")])
        assert "knowledge" not in {a.id for a in state.available_agents}
        assert "progress" in {a.id for a in state.available_agents}
        return PlannerDecision(finish=True)
    s.o._planner.decide = AsyncMock(side_effect=decide)
    request_id = await s.o.accept(s.user, body())
    await s.o.run(request_id)
    s.o._agents.run.assert_awaited_once()
    assert s.requests.rows[request_id].state == "COMPLETED"
