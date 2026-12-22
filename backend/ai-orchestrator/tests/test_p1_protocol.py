import json
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.context.base import MemoryContext
from ai_orchestrator.contracts.agent import AgentResult
from ai_orchestrator.contracts.common import Citation, Notice
from ai_orchestrator.core.errors import AiError
from ai_orchestrator.model_gateway.types import ModelCallMeta, ModelReply
from ai_orchestrator.orchestration.intent import IntentClassifier
from ai_orchestrator.orchestration.planners.base import PlannerState
from ai_orchestrator.orchestration.planners.llm_planner import LlmPlanner
from ai_orchestrator.orchestration.synthesis import Synthesizer
from ai_orchestrator.streaming.sse import stream_events


def meta():
    return ModelCallMeta(uuid4(), uuid4(), uuid4(), uuid4())


@pytest.mark.parametrize(
    "answer,expected", [(" RISK_ANALYSIS\n", "RISK_ANALYSIS"), ("made-up", "CHAT"), (None, "CHAT")]
)
async def test_intent_only_accepts_known_mode(answer, expected):
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=ModelReply("fake", answer)))
    assert (
        await IntentClassifier(models, "Classify only", ["CHAT", "RISK_ANALYSIS"]).classify("Risk", MemoryContext.empty(), meta())
        == expected
    )


@pytest.mark.parametrize(
    "decision",
    [
        {"finish": False, "dispatch": [{"agentId": "unknown", "instruction": "x"}]},
        {"finish": True, "dispatch": [{"agentId": "risk", "instruction": "x"}]},
        {"finish": False, "dispatch": []},
        {"finish": "false", "dispatch": []},
        {
            "finish": False,
            "dispatch": [{"agentId": "risk", "instruction": "x", "useResultsOf": [str(uuid4())]}],
        },
        {"finish": False, "dispatch": [{"agentId": "risk", "instruction": "x"}] * 2},
    ],
)
async def test_invalid_plan_never_reaches_dispatch(decision):
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=ModelReply("fake", json.dumps(decision))))
    state = PlannerState(
        "RISK_ANALYSIS", "Risk", MemoryContext.empty(), [SimpleNamespace(id="risk", description="Risk analysis")], [], 100, 3, 1
    )
    with pytest.raises(AiError):
        await LlmPlanner(models, "JSON").decide(state, meta())


async def test_valid_plan_preserves_upstream_uuid():
    run_id = uuid4()
    result = AgentResult(request_id=uuid4(), agent_run_id=run_id, agent_id="risk", status="SUCCEEDED")
    models = SimpleNamespace(
        complete=AsyncMock(
            return_value=ModelReply(
                "fake",
                json.dumps(
                    {
                        "finish": False,
                        "dispatch": [
                            {"agentId": "planning", "instruction": "Recommendation", "useResultsOf": [str(run_id)]}
                        ],
                    }
                ),
            )
        )
    )
    state = PlannerState(
        "RISK_ANALYSIS", "Risk", MemoryContext.empty(), [SimpleNamespace(id="planning", description="Planning")], [result], 100, 3, 1
    )
    decision = await LlmPlanner(models, "JSON").decide(state, meta())
    assert decision.dispatch[0].use_results_of == [run_id]
    assert models.complete.call_args.kwargs["json_output"] is True


async def test_synthesis_streams_deduplicates_sources_and_notices():
    async def stream(*args):
        yield "First chunk"
        yield ""
        yield "Second chunk"

    m = meta()
    citation = Citation(id="task-1", kind="TASK", ref_id="1", title="Task", link="/task/1")
    notice = Notice(kind="INSUFFICIENT_INFO", message="History is unavailable")
    results = [
        AgentResult(
            request_id=m.request_id,
            agent_run_id=uuid4(),
            agent_id=a,
            status="SUCCEEDED",
            citations=[citation],
            notices=[notice],
        )
        for a in ("progress", "risk")
    ]
    events = SimpleNamespace(publish=AsyncMock())
    answer = await Synthesizer(SimpleNamespace(stream=stream), "Synthesize", events).run(
        request_id=m.request_id,
        user_message="Analyze",
        memory=MemoryContext.empty(),
        results=results,
        partial=True,
        meta=m,
    )
    published = [c.args[0] for c in events.publish.call_args_list]
    assert answer == "First chunkSecond chunk"
    assert [e.event for e in published] == [
        "synthesis.started",
        "answer",
        "answer",
        "citation",
        "notice",
        "notice",
    ]
    assert published[3].model_dump(by_alias=True)["citation"]["refId"] == "1"


@pytest.mark.parametrize("terminal", ["done", "error"])
async def test_sse_reads_preexisting_meta_then_heartbeat_then_terminal(terminal):
    redis = SimpleNamespace(
        xread=AsyncMock(
            side_effect=[
                [("key", [("1700000-0", {"seq": "1", "event": "meta", "data": "{}"})])],
                [],
                [(b"key", [(b"1700001-0", {b"seq": b"2", b"event": terminal.encode(), b"data": b"{}"})])],
            ]
        )
    )
    received = [event async for event in stream_events(redis, uuid4(), None)]
    assert received == [
        {"id": "1", "event": "meta", "data": "{}"},
        {"comment": "ping"},
        {"id": "2", "event": terminal, "data": "{}"},
    ]
    assert list(redis.xread.call_args_list[0].args[0].values()) == ["0-0"]
    assert list(redis.xread.call_args_list[1].args[0].values()) == ["1700000-0"]


async def test_sse_numeric_seq_is_not_used_as_redis_cursor():
    redis = SimpleNamespace(
        xread=AsyncMock(
            return_value=[
                (
                    "key",
                    [
                        ("1700000-0", {"seq": "1", "event": "meta", "data": "{}"}),
                        ("1700001-0", {"seq": "2", "event": "done", "data": "{}"}),
                    ],
                )
            ]
        )
    )
    assert [e async for e in stream_events(redis, uuid4(), 1)] == [{"id": "2", "event": "done", "data": "{}"}]
