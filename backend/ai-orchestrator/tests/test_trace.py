"""Request trace: every step a request takes is recorded under the step that caused it."""

import asyncio
import json
import sys
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.agents.runner import AgentRunner
from ai_orchestrator.contracts.agent import AgentTask
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.orchestration.planners.base import AgentDispatch, PlannerDecision
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.outbound_auth.forward_user_headers import ForwardUserHeaders
from ai_orchestrator.tools.runtime import ToolRuntime
from ai_orchestrator.tracing.tracer import Tracer
from tests.test_p1_orchestration import body, setup  # noqa: F401 - setup is a fixture
from tests.test_p2_integration import provider_reply


class MemoryTrace:
    def __init__(self, *, fail=False):
        self.steps: dict[int, dict] = {}
        self.fail = fail

    async def start(self, *, request_id, parent_id, kind, name, round=None, agent_run_id=None,
                    prompt_version=None, input=None):
        if self.fail:
            raise ConnectionError("database down")
        step_id = len(self.steps) + 1
        self.steps[step_id] = {
            "id": step_id, "request_id": request_id, "parent_id": parent_id, "kind": kind, "name": name,
            "round": round, "agent_run_id": agent_run_id, "prompt_version": prompt_version, "input": input,
            "status": "RUNNING", "output": None, "error": None, "model": None,
        }
        return step_id

    async def finish(self, step_id, *, status, output, error, model):
        self.steps[step_id].update(status=status, output=output, error=error, model=model)

    async def mark(self, step_id, *, status, error):
        self.steps[step_id].update(status=status, error=error)

    def of(self, kind):
        return [step for step in self.steps.values() if step["kind"] == kind]

    def children(self, step):
        return [child for child in self.steps.values() if child["parent_id"] == step["id"]]


async def test_parallel_children_hang_under_the_step_that_started_them():
    trace = MemoryTrace()
    tracer = Tracer(trace)
    rid = uuid4()

    async def agent(name):
        async with tracer.step(rid, "AGENT", name):
            await asyncio.sleep(0.01)
            async with tracer.step(rid, "MODEL_CALL", "agent", nest=False):
                pass
            async with tracer.step(rid, "TOOL_CALL", "list_tasks", nest=False):
                pass

    async with tracer.step(rid, "PLAN", "planner", round=1) as plan:
        await asyncio.gather(asyncio.create_task(agent("progress")), asyncio.create_task(agent("risk")))
    async with tracer.step(rid, "SYNTHESIS", "synthesizer"):
        pass

    [plan_row] = trace.of("PLAN")
    agents = trace.children(plan_row)
    assert plan_row["id"] == plan.id and {a["name"] for a in agents} == {"progress", "risk"}
    for agent_row in agents:
        assert [c["kind"] for c in trace.children(agent_row)] == ["MODEL_CALL", "TOOL_CALL"]
    # Leaf steps never become parents, and the context is restored after each block.
    assert trace.of("SYNTHESIS")[0]["parent_id"] is None
    assert all(step["status"] == "SUCCEEDED" for step in trace.steps.values())


async def test_a_step_ends_failed_or_cancelled_with_its_block():
    trace = MemoryTrace()
    tracer = Tracer(trace)
    with pytest.raises(ValueError):
        async with tracer.step(uuid4(), "PLAN", "planner"):
            raise ValueError("bad plan")
    with pytest.raises(TimeoutError):
        async with asyncio.timeout(0.01), tracer.step(uuid4(), "AGENT", "progress"):
            await asyncio.sleep(1)
    failed, cancelled = trace.steps.values()
    assert (failed["status"], failed["error"]) == ("FAILED", "ValueError: bad plan")
    assert cancelled["status"] == "CANCELLED"


async def test_a_trace_that_cannot_be_written_never_fails_the_request(caplog):
    tracer = Tracer(MemoryTrace(fail=True))
    async with tracer.step(uuid4(), "PLAN", "planner") as step:
        step.output = {"finish": True}
    assert step.id is None
    await tracer.reject(step.id, "ignored")
    assert "Trace step not recorded" in caplog.text


@pytest.fixture
def agent_harness(monkeypatch):
    load_plugins()
    config = load_config(Path(__file__).resolve().parents[1] / "config")
    provider = SimpleNamespace(acompletion=AsyncMock())
    monkeypatch.setitem(sys.modules, "litellm", provider)
    trace = MemoryTrace()
    tracer = Tracer(trace)
    events = SimpleNamespace(publish=AsyncMock())
    usage = SimpleNamespace(record_model_call=AsyncMock(), record_tool_call=AsyncMock())
    connector = SimpleNamespace(invoke=AsyncMock())
    models = ModelGateway(config.models, usage, tracer)
    tools = ToolRuntime(
        config, {"http": connector}, {"forward_user_headers": ForwardUserHeaders()},
        SimpleNamespace(), events, usage, tracer,
    )
    runs = SimpleNamespace(start=AsyncMock(), finish=AsyncMock())
    runner = AgentRunner(config, models, tools, {}, events, SimpleNamespace(agent_runs=runs), tracer)
    task = AgentTask(
        request_id=uuid4(), agent_run_id=uuid4(), agent_id="progress", instruction="Summarize tasks",
        workspace_id=uuid4(), user_id=uuid4(), username="Student", trace_id="trace-test",
        project_id=uuid4(), deadline=datetime.now(UTC) + timedelta(minutes=1),
    )
    return SimpleNamespace(provider=provider, trace=trace, usage=usage, connector=connector, runner=runner, task=task)


async def test_an_agent_run_records_what_it_asked_saw_and_answered(agent_harness):
    h = agent_harness
    issue_id = uuid4()
    final = {"summary": "One task observed", "changes": [
        {"text": "The task is in progress", "citationIds": [f"task-{issue_id}"]},
    ]}
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("call-read", "list_tasks", {})]),
        provider_reply("not json"),
        provider_reply(json.dumps(final)),
    ]
    h.connector.invoke.return_value = {"data": {"items": [{
        "id": str(issue_id), "title": "Implement API", "state": {"name": "Doing", "category": "STARTED"},
        "assignees": [],
    }]}}

    result = await h.runner.run(h.task)

    assert result.status == "SUCCEEDED"
    [agent] = h.trace.of("AGENT")
    assert (agent["name"], agent["agent_run_id"], agent["prompt_version"]) == (
        "progress", h.task.agent_run_id, "progress.v1.md",
    )
    assert agent["input"]["instruction"] == "Summarize tasks"
    assert (agent["status"], agent["output"]["output"]) == ("SUCCEEDED", final)
    steps = h.trace.children(agent)
    assert [s["kind"] for s in steps] == ["MODEL_CALL", "TOOL_CALL", "MODEL_CALL", "MODEL_CALL"]
    asked, tool, rejected, answered = steps
    assert asked["output"]["toolCalls"][0]["name"] == "list_tasks" and asked["model"]
    # The data the agent was given at the time, which later changes in the business system cannot alter.
    assert tool["input"] == {"arguments": {}}
    assert tool["output"]["data"][0]["title"] == "Implement API"
    assert (rejected["status"], rejected["output"]["content"]) == ("REJECTED", "not json")
    assert rejected["error"]
    assert answered["status"] == "SUCCEEDED"
    # Usage rows point at the step that spent the tokens.
    linked = [call.kwargs["trace_step_id"] for call in h.usage.record_model_call.await_args_list]
    assert linked == [asked["id"], rejected["id"], answered["id"]]
    assert h.usage.record_tool_call.await_args.kwargs["trace_step_id"] == tool["id"]


async def test_a_disallowed_tool_call_is_traced_as_failed(agent_harness):
    h = agent_harness
    h.provider.acompletion.side_effect = [
        provider_reply(calls=[("call-write", "update_task_state", {"taskId": "x"})]),
        provider_reply(json.dumps({"summary": "Nothing changed", "changes": []})),
    ]
    await h.runner.run(h.task)
    [tool] = h.trace.of("TOOL_CALL")
    assert tool["status"] == "FAILED" and "not allowed" in tool["error"]


async def test_auto_mode_trace_shows_intent_each_round_its_agents_and_synthesis(setup):  # noqa: F811
    s = setup
    trace = MemoryTrace()
    s.o._tracer = Tracer(trace)
    original = s.o._agents.run.side_effect

    async def agent(task):
        # Stands in for the runner, which records its run under whatever step is current.
        async with s.o._tracer.step(task.request_id, "AGENT", task.agent_id, agent_run_id=task.agent_run_id):
            return await original(task)

    async def planner(state, meta):
        if not state.results:
            return PlannerDecision([AgentDispatch("progress", "Progress"), AgentDispatch("risk", "Risk")])
        return PlannerDecision(finish=True, reason="Enough evidence")

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.side_effect = planner
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)

    top = [step for step in trace.steps.values() if step["parent_id"] is None]
    assert [(step["kind"], step["round"]) for step in top] == [
        ("INTENT", None), ("PLAN", 1), ("PLAN", 2), ("SYNTHESIS", None),
    ]
    intent, first, second, synthesis = top
    assert intent["output"] == {"mode": "RISK_ANALYSIS"} and intent["prompt_version"] == "intent.v2.md"
    assert [d["agentId"] for d in first["output"]["dispatch"]] == ["progress", "risk"]
    assert {child["name"] for child in trace.children(first)} == {"progress", "risk"}
    assert (second["output"]["finish"], second["output"]["reason"]) == (True, "Enough evidence")
    assert len(second["input"]["resultRunIds"]) == 2 and trace.children(second) == []
    assert synthesis["output"] == {"answer": "Test answer"}
    assert all(step["request_id"] == rid for step in trace.steps.values())


async def test_a_plan_that_breaks_the_rules_is_traced_with_the_decision_and_the_error(setup):  # noqa: F811
    s = setup
    trace = MemoryTrace()
    s.o._tracer = Tracer(trace)
    s.o._planner.decide.return_value = PlannerDecision([AgentDispatch("no-such-agent", "Go")])
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    [plan] = trace.of("PLAN")
    assert plan["output"]["dispatch"][0]["agentId"] == "no-such-agent"
    assert plan["status"] == "FAILED" and plan["error"]
    assert s.requests.rows[rid].state == "FAILED"
