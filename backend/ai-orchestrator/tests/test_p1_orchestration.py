import asyncio
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.billing.port import AdmitResult
from ai_orchestrator.context.truncate import TruncateStrategy
from ai_orchestrator.contracts.agent import AgentResult
from ai_orchestrator.contracts.api import CreateAiRequest
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.orchestration.orchestrator import Orchestrator
from ai_orchestrator.orchestration.planners.base import ActionReview, AgentDispatch, PlannerDecision
from ai_orchestrator.orchestration.state_machine import LEASED, RequestState, sources
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.persistence.repositories.requests import AdmissionResult, Transitioned
from ai_orchestrator.plugins import load_plugins


class MemoryRedis:
    def __init__(self):
        self.values = {}
        self.expirations = []

    async def incr(self, key):
        self.values[key] = self.values.get(key, 0) + 1
        return self.values[key]

    async def decr(self, key):
        self.values[key] = self.values.get(key, 0) - 1
        return self.values[key]

    async def set(self, key, value):
        self.values[key] = value

    async def get(self, key):
        return self.values.get(key)

    async def exists(self, key):
        return key in self.values

    async def expire(self, key, seconds):
        self.expirations.append((key, seconds))


class MemoryRequests:
    def __init__(self):
        self.rows = {}
        self.admissions = []
        self.updates = []
        self.transitions = []
        self.claims = 0
        self.stale = []

    async def find_by_client_request_id(self, user_id, client_request_id):
        return next(
            (
                r
                for r in self.rows.values()
                if r.user_id == user_id and r.client_request_id == client_request_id
            ),
            None,
        )

    async def admit(self, **kw):
        existing = await self.find_by_client_request_id(kw["user_id"], kw["client_request_id"])
        if existing:
            return AdmissionResult(existing, False)
        self.admissions.append(kw)
        row = SimpleNamespace(
            **{k: v for k, v in kw.items() if k != "conversation_id"},
            id=uuid4(),
            conversation_id=kw["conversation_id"] or uuid4(),
            started_at=datetime.now(UTC),
            state="ADMITTED",
            mode=None,
            status=None,
        )
        self.rows[row.id] = row
        return AdmissionResult(row, True)

    async def get(self, request_id):
        return self.rows.get(request_id)

    async def update(self, request_id, **kw):
        assert "state" not in kw, "state changes must go through transition()"
        self.updates.append((request_id, kw))
        for key, value in kw.items():
            setattr(self.rows[request_id], key, value)

    async def transition(self, request_id, target, *, reason, **fields):
        row = self.rows.get(request_id)
        if row is None or row.state not in sources(target):
            return None
        self.transitions.append((request_id, row.state, target, reason))
        moved = Transitioned(request_id, RequestState(row.state), target, row.user_id, row.reservation_id)
        row.state = target.value
        for key, value in fields.items():
            if value is not None:
                setattr(row, key, value)
        return moved

    async def claim_for_run(self, request_id):
        claimed = await self.transition(request_id, RequestState.RUNNING, reason="claimed for run") is not None
        self.claims += claimed
        return claimed

    async def heartbeat(self, request_id):
        row = self.rows.get(request_id)
        return row is not None and row.state in LEASED

    async def list_stale(self, *, stale_after, limit=100):
        return [self.rows[request_id] for request_id in self.stale]


class MemoryActions:
    """Plays both ActionService (release / withdraw) and the actions repository (get) for the orchestrator."""

    def __init__(self):
        self.rows = {}
        self.released = []
        self.withdrawals = []

    def add(self, request_id, tool_id="create_task", summary="Create task", args=None):
        row = SimpleNamespace(id=uuid4(), request_id=request_id, tool_id=tool_id, summary=summary,
                              args=args or {"title": summary}, status="HELD", reason=None)
        self.rows[row.id] = row
        return row.id

    async def get(self, action_id):
        return self.rows.get(action_id)

    async def release(self, action_ids):
        released = [i for i in action_ids if self.rows[i].status == "HELD"]
        for action_id in released:
            self.rows[action_id].status = "PROPOSED"
        self.released.extend(released)
        return released

    async def withdraw(self, action_ids, reason):
        for action_id in action_ids:
            if self.rows[action_id].status == "HELD":
                self.rows[action_id].status, self.rows[action_id].reason = "WITHDRAWN", reason
                self.withdrawals.append((action_id, reason))

    async def withdraw_open(self, request_id, reason):
        for row in self.rows.values():
            if row.request_id == request_id and row.status in ("HELD", "PROPOSED"):
                row.status, row.reason = "WITHDRAWN", reason


@pytest.fixture
def setup():
    load_plugins()
    config = load_config(Path(__file__).parents[1] / "config")
    redis = MemoryRedis()
    requests = MemoryRequests()
    actions = MemoryActions()
    events = []

    async def publish(event):
        events.append(event)
        redis.values[redis_keys.request_events(event.request_id)] = True
        return len(events)

    async def agent(task):
        return AgentResult(
            request_id=task.request_id,
            agent_run_id=task.agent_run_id,
            agent_id=task.agent_id,
            status="SUCCEEDED",
            output={"summary": "Test result"},
        )

    repos = SimpleNamespace(
        requests=requests,
        conversations=SimpleNamespace(recent_messages=AsyncMock(return_value=[]), add_message=AsyncMock()),
        usage=SimpleNamespace(list_for_request=AsyncMock(return_value=[])),
        actions=actions,
    )
    obj = Orchestrator(
        config=config,
        access_checker=SimpleNamespace(require=AsyncMock(return_value=SimpleNamespace(workspace_id=uuid4()))),
        billing=SimpleNamespace(
            admit=AsyncMock(return_value=AdmitResult("ALLOW", "reservation")), release=AsyncMock()
        ),
        intent=SimpleNamespace(classify=AsyncMock(return_value="RISK_ANALYSIS")),
        planner=SimpleNamespace(decide=AsyncMock(return_value=PlannerDecision(finish=True))),
        context_strategy=TruncateStrategy(SimpleNamespace(messages=repos.conversations)),
        agent_dispatcher=SimpleNamespace(run=AsyncMock(side_effect=agent)),
        synthesizer=SimpleNamespace(run=AsyncMock(return_value="Test answer")),
        events=SimpleNamespace(publish=AsyncMock(side_effect=publish), close=AsyncMock()),
        repositories=repos,
        usage_reporter=SimpleNamespace(report=AsyncMock(return_value=False)),
        redis=redis,
        actions=actions,
    )
    return SimpleNamespace(
        o=obj,
        redis=redis,
        requests=requests,
        actions=actions,
        repos=repos,
        events=events,
        user=UserContext(uuid4(), "student", "trace-test"),
    )


def body(**kw):
    return CreateAiRequest(client_request_id=uuid4(), project_id=uuid4(), message="Check project risks", **kw)


async def test_direct_mode_skips_planner_and_duplicate_run_does_nothing(setup):
    s = setup
    req = body(agent_id="progress", task_id=uuid4())
    request_id = await s.o.accept(s.user, req)
    assert s.events[0].event == "meta" and s.events[0].mode == "DIRECT"
    await asyncio.gather(s.o.run(request_id), s.o.run(request_id))
    s.o._intent.classify.assert_not_awaited()
    s.o._planner.decide.assert_not_awaited()
    s.o._agents.run.assert_awaited_once()
    task = s.o._agents.run.call_args.args[0]
    assert task.task_id == req.task_id and task.trace_id == s.user.trace_id
    assert s.requests.rows[request_id].state == "COMPLETED"
    assert s.events[-1].event == "done"
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    s.o._usage_reporter.report.assert_awaited_once_with(request_id, "ANSWER_SAVED", trace_id=s.user.trace_id)
    await s.o.run(request_id)
    assert s.requests.claims == 1


async def test_limit_two_releases_only_rejected_attempt_and_is_user_scoped(setup):
    s = setup
    await s.o.accept(s.user, body())
    await s.o.accept(s.user, body())
    with pytest.raises(AiError) as caught:
        await s.o.accept(s.user, body())
    assert caught.value.code == ErrorCode.TOO_MANY_REQUESTS
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 2
    await s.o.accept(UserContext(uuid4(), None, "other"), body())
    assert len(s.requests.admissions) == 3


async def test_duplicate_at_limit_does_not_add_message_meta_or_slot(setup):
    s = setup
    req = body()
    request_id = await s.o.accept(s.user, req)
    await s.o.accept(s.user, body())
    assert await s.o.accept(s.user, req) == request_id
    assert len(s.requests.admissions) == 2 and len(s.events) == 2
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 2


async def test_terminal_expired_stream_returns_410_but_running_empty_stream_is_reused(setup):
    s = setup
    req = body()
    request_id = await s.o.accept(s.user, req)
    del s.redis.values[redis_keys.request_events(request_id)]
    assert await s.o.accept(s.user, req) == request_id
    s.requests.rows[request_id].state = "COMPLETED"
    with pytest.raises(AiError) as caught:
        await s.o.accept(s.user, req)
    assert caught.value.code == ErrorCode.ACTION_EXPIRED


@pytest.mark.parametrize("failure", ["permission", "billing", "database", "meta"])
async def test_admission_failure_compensates_slot_and_reservation(setup, failure):
    s = setup
    if failure == "permission":
        s.o._access.require.side_effect = AiError(ErrorCode.PROJECT_FORBIDDEN, "denied")
    elif failure == "billing":
        s.o._billing.admit.return_value = AdmitResult("DENY", "reservation")
    elif failure == "database":
        s.requests.admit = AsyncMock(side_effect=RuntimeError("database failed"))
    else:
        s.o._events.publish.side_effect = RuntimeError("redis failed")
    with pytest.raises((AiError, RuntimeError)):
        await s.o.accept(s.user, body())
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    if failure != "permission":
        s.o._billing.release.assert_awaited_once()
    if failure == "meta":
        assert next(iter(s.requests.rows.values())).state == "FAILED"


async def test_database_race_loser_compensates_only_its_temporary_resources(setup):
    s = setup
    req = body()
    rid = await s.o.accept(s.user, req)
    row = s.requests.rows[rid]
    s.requests.find_by_client_request_id = AsyncMock(return_value=None)
    s.requests.admit = AsyncMock(return_value=AdmissionResult(row, False))
    assert await s.o.accept(s.user, req) == rid
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 1
    assert len(s.events) == 1
    s.o._billing.release.assert_awaited_once()


async def test_invalid_agent_rejected_before_acquiring_slot(setup):
    with pytest.raises(AiError) as caught:
        await setup.o.accept(setup.user, body(agent_id="unknown"))
    assert caught.value.code == ErrorCode.INVALID_ARGUMENT
    assert not setup.redis.values


async def test_parallel_agents_and_next_round_gets_exact_upstream_result(setup):
    s = setup
    active, peak = 0, 0
    original = s.o._agents.run.side_effect

    async def agent(task):
        nonlocal active, peak
        active += 1
        peak = max(peak, active)
        await asyncio.sleep(0.01)
        active -= 1
        return await original(task)

    async def planner(state, meta):
        assert {a.id for a in state.available_agents} == {"progress", "risk", "planning"}
        if not state.results:
            return PlannerDecision([AgentDispatch("progress", "Progress"), AgentDispatch("risk", "Risk")])
        if len(state.results) == 2:
            risk = next(r for r in state.results if r.agent_id == "risk")
            return PlannerDecision([AgentDispatch("planning", "Recommendation", [risk.agent_run_id])])
        return PlannerDecision(finish=True)

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.side_effect = planner
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert peak == 2 and s.requests.rows[rid].status == "SUCCEEDED"
    task = s.o._agents.run.call_args.args[0]
    assert task.agent_id == "planning" and len(task.upstream_results) == 1
    assert task.upstream_results[0].agent_id == "risk"


async def test_step_budget_summarizes_partial_and_stops_dispatch(setup):
    s = setup
    s.o._planner.decide.return_value = PlannerDecision([AgentDispatch("risk", "Risk")])
    rid = await s.o.accept(s.user, body())
    s.requests.rows[rid].budget["max_steps"] = 1
    await s.o.run(rid)
    assert s.o._agents.run.await_count == 1
    assert s.requests.rows[rid].status == "PARTIAL"
    assert s.o._synthesizer.run.call_args.kwargs["partial"] is True


async def test_planner_token_cost_prevents_dispatch_and_done_totals_include_all_model_calls(setup):
    s = setup
    s.o._planner.decide.return_value = PlannerDecision([AgentDispatch("risk", "Risk")])
    row = SimpleNamespace(
        kind="MODEL", input_cache_hit_tokens=2, input_cache_miss_tokens=3, output_tokens=4, reasoning_tokens=1
    )
    s.repos.usage.list_for_request.side_effect = [[], [row], [row]]
    rid = await s.o.accept(s.user, body())
    s.requests.rows[rid].budget["max_tokens"] = 10
    await s.o.run(rid)
    s.o._agents.run.assert_not_awaited()
    assert s.events[-1].tokens.total == 10
    assert s.requests.rows[rid].status == "PARTIAL"


async def test_run_failure_releases_resources_reports_and_hides_internal_error(setup):
    s = setup
    s.o._agents.run.side_effect = RuntimeError("private upstream detail")
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    assert s.events[-1].event == "error"
    assert "private" not in s.events[-1].message
    assert s.requests.rows[rid].state == "FAILED"
    s.o._billing.release.assert_awaited_once()
    s.o._usage_reporter.report.assert_awaited_once()
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0


async def test_close_failure_still_releases_slot_and_keeps_the_committed_state(setup, caplog):
    s = setup
    s.o._events.close.side_effect = RuntimeError("close failure")
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    assert s.requests.rows[rid].state == "COMPLETED"
    assert "Terminal step close failed" in caplog.text


async def test_failed_sibling_is_cancelled_before_error_terminal(setup):
    s = setup
    cancelled = asyncio.Event()

    async def agent(task):
        if task.agent_id == "progress":
            await asyncio.sleep(0)
            raise RuntimeError("failed")
        try:
            await asyncio.sleep(60)
        finally:
            cancelled.set()

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.return_value = PlannerDecision(
        [AgentDispatch("progress", "a"), AgentDispatch("risk", "b")]
    )
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert cancelled.is_set() and s.events[-1].event == "error"


async def test_current_message_not_duplicated_or_replaced_by_concurrent_history(setup):
    s = setup
    req = body(agent_id="progress")
    rid = await s.o.accept(s.user, req)
    start = s.requests.rows[rid].started_at
    s.repos.conversations.recent_messages.return_value = [
        SimpleNamespace(
            request_id=uuid4(),
            role="USER",
            content="Earlier message",
            tokens=4,
            created_at=start - timedelta(seconds=1),
        ),
        SimpleNamespace(request_id=rid, role="USER", content=req.message, tokens=10, created_at=start),
        SimpleNamespace(request_id=uuid4(), role="USER", content="Another concurrent question", tokens=10, created_at=start),
    ]
    await s.o.run(rid)
    kw = s.o._synthesizer.run.call_args.kwargs
    assert kw["user_message"] == req.message and [h.content for h in kw["memory"].recent] == ["Earlier message"]


async def test_shutdown_cancellation_releases_slot(setup):
    s = setup
    s.o._agents.run.side_effect = asyncio.CancelledError()
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    with pytest.raises(asyncio.CancelledError):
        await s.o.run(rid)
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    assert s.requests.rows[rid].state == "FAILED"


async def test_timeout_keeps_completed_sibling_result(setup):
    s = setup
    original = s.o._agents.run.side_effect

    async def agent(task):
        if task.agent_id == "risk":
            await asyncio.sleep(60)
        return await original(task)

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.return_value = PlannerDecision(
        [AgentDispatch("progress", "a"), AgentDispatch("risk", "b")]
    )
    rid = await s.o.accept(s.user, body())
    s.requests.rows[rid].budget["max_duration_seconds"] = 1
    await s.o.run(rid)
    assert s.requests.rows[rid].status == "PARTIAL"
    results = s.o._synthesizer.run.call_args.kwargs["results"]
    assert [r.agent_id for r in results] == ["progress"]


async def test_read_failure_after_claim_releases_owned_slot(setup):
    s = setup
    rid = await s.o.accept(s.user, body())
    s.requests.get = AsyncMock(side_effect=RuntimeError("database unavailable"))
    await s.o.run(rid)
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    assert s.events[-1].event == "error"


async def test_done_delivery_failure_does_not_rewrite_committed_success(setup):
    s = setup
    publish = s.o._events.publish.side_effect

    async def fail_done(event):
        if event.event == "done":
            raise RuntimeError("stream unavailable")
        return await publish(event)

    s.o._events.publish.side_effect = fail_done
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    assert s.requests.rows[rid].state == "COMPLETED"
    s.o._billing.release.assert_not_awaited()
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0


async def test_zero_budget_skips_classification_and_dispatch(setup):
    s = setup
    rid = await s.o.accept(s.user, body())
    s.requests.rows[rid].budget["max_tokens"] = 0
    await s.o.run(rid)
    s.o._intent.classify.assert_not_awaited()
    s.o._planner.decide.assert_not_awaited()
    s.o._agents.run.assert_not_awaited()
    assert s.requests.rows[rid].status == "PARTIAL"


async def test_mode_duration_limit_cancels_in_flight_agent(setup):
    s = setup
    profiles = dict(s.o._config.budget.profiles)
    profiles["short"] = profiles["default"].model_copy(update={"max_duration_seconds": 1})
    modes = dict(s.o._config.modes)
    modes["RISK_ANALYSIS"] = modes["RISK_ANALYSIS"].model_copy(update={"budget_profile": "short"})
    s.o._config = s.o._config.model_copy(
        update={
            "budget": s.o._config.budget.model_copy(update={"profiles": profiles}),
            "modes": modes,
        }
    )
    cancelled = asyncio.Event()

    async def slow_agent(task):
        try:
            await asyncio.sleep(60)
        finally:
            cancelled.set()

    s.o._agents.run.side_effect = slow_agent
    s.o._planner.decide.return_value = PlannerDecision([AgentDispatch("risk", "Risk")])
    rid = await s.o.accept(s.user, body())
    await asyncio.wait_for(s.o.run(rid), timeout=3)
    assert cancelled.is_set()
    assert s.requests.rows[rid].status == "PARTIAL"


async def test_no_enabled_agents_returns_partial_without_planning(setup):
    s = setup
    s.o._config = s.o._config.model_copy(
        update={
            "agents": {
                key: value.model_copy(update={"enabled": False}) for key, value in s.o._config.agents.items()
            },
        }
    )
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    s.o._planner.decide.assert_not_awaited()
    assert s.requests.rows[rid].status == "PARTIAL"


async def test_limit_message_matches_config(setup):
    s = setup
    s.o._config = s.o._config.model_copy(
        update={
            "budget": s.o._config.budget.model_copy(update={"max_concurrent_requests_per_user": 1}),
        }
    )
    await s.o.accept(s.user, body())
    with pytest.raises(AiError, match="1 concurrent"):
        await s.o.accept(s.user, body())


@pytest.mark.parametrize("outcome", ["Task T1 was created successfully.", "Task creation failed: permission denied."])
async def test_action_result_reaches_followup_context_without_claiming_success(setup, outcome):
    s = setup
    rid = await s.o.accept(s.user, body())
    start = s.requests.rows[rid].started_at
    s.repos.conversations.recent_messages.return_value = [
        SimpleNamespace(request_id=uuid4(), role="ACTION_RESULT", content=outcome,
                        tokens=0, created_at=start - timedelta(seconds=1)),
        SimpleNamespace(request_id=uuid4(), role="ACTION_RESULT", content="Future result",
                        tokens=0, created_at=start + timedelta(seconds=1)),
    ]
    await s.o.run(rid)
    memory = s.o._synthesizer.run.call_args.kwargs["memory"]
    history = memory.recent
    assert len(history) == 1
    assert history[0].role == "assistant"
    assert history[0].content == "[Action result]\n" + outcome
    assert history[0].tokens > 0
    assert s.o._intent.classify.call_args.args[1].recent == history
    assert s.o._planner.decide.call_args.args[0].memory.recent == history


@pytest.mark.parametrize("failure", [AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "private model error"), TimeoutError()])
async def test_recoverable_agent_failure_keeps_successful_sibling(setup, failure):
    s = setup
    completed = asyncio.Event()

    async def agent(task):
        if task.agent_id == "risk":
            raise failure
        await asyncio.sleep(0.01)
        completed.set()
        return AgentResult(request_id=task.request_id, agent_run_id=task.agent_run_id,
                           agent_id=task.agent_id, status="SUCCEEDED", output={"summary": "Progress verified"})

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.return_value = PlannerDecision(
        [AgentDispatch("risk", "Risk"), AgentDispatch("progress", "Progress")]
    )
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert completed.is_set()
    assert s.requests.rows[rid].status == "PARTIAL"
    assert s.events[-1].event == "done"
    summary = s.o._synthesizer.run.call_args.kwargs
    assert summary["partial"] is True
    results = {r.agent_id: r for r in summary["results"]}
    assert results["progress"].output == {"summary": "Progress verified"}
    assert results["risk"].status == "FAILED"
    assert "private" not in results["risk"].model_dump_json()
    assert s.o._planner.decide.await_count == 1
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0


async def test_all_agents_unavailable_returns_error_without_synthesis(setup):
    s = setup
    s.o._agents.run.side_effect = AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "private")
    s.o._planner.decide.return_value = PlannerDecision(
        [AgentDispatch("risk", "Risk"), AgentDispatch("progress", "Progress")]
    )
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert s.requests.rows[rid].state == "FAILED"
    assert s.events[-1].event == "error"
    s.o._synthesizer.run.assert_not_awaited()
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0


async def test_permission_error_remains_fatal(setup):
    s = setup
    s.o._agents.run.side_effect = AiError(ErrorCode.PROJECT_FORBIDDEN, "Access denied")
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    assert s.requests.rows[rid].state == "FAILED"
    assert s.events[-1].code == ErrorCode.PROJECT_FORBIDDEN
    s.o._synthesizer.run.assert_not_awaited()


# ---------- unified state changes: transition log, cancel, lease, sweeper ----------


def lease_config(o, heartbeat=1, stale=2):
    runtime = o._config.runtime.model_copy(
        update={"request_heartbeat_seconds": heartbeat, "request_stale_after_seconds": stale}
    )
    return o._config.model_copy(update={"runtime": runtime})


async def test_every_state_change_is_a_recorded_transition(setup):
    s = setup
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    await s.o.run(rid)
    assert [(old, new.value, reason) for _, old, new, reason in s.requests.transitions] == [
        ("ADMITTED", "RUNNING", "claimed for run"),
        ("RUNNING", "SYNTHESIZING", "ANALYSIS_DONE"),
        ("SYNTHESIZING", "COMPLETED", "ANSWER_SAVED"),
    ]


async def test_cancel_while_running_settles_once_and_stops_the_run(setup):
    s = setup
    s.o._config = lease_config(s.o)
    stopped = asyncio.Event()

    async def slow_agent(task):
        try:
            await asyncio.sleep(60)
        finally:
            stopped.set()

    s.o._agents.run.side_effect = slow_agent
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    run = asyncio.create_task(s.o.run(rid))
    await asyncio.sleep(0.05)
    await s.o.cancel(rid, s.user)
    assert s.requests.rows[rid].state == "CANCELLED"
    assert s.events[-1].event == "done" and s.events[-1].status == "CANCELLED"
    with pytest.raises(asyncio.CancelledError):
        await asyncio.wait_for(run, timeout=3)
    assert stopped.is_set()
    assert s.requests.rows[rid].state == "CANCELLED"
    s.o._billing.release.assert_awaited_once_with("reservation", "USER_CANCELLED")
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    s.o._synthesizer.run.assert_not_awaited()


async def test_cancel_is_idempotent_and_scoped_to_the_owner(setup):
    s = setup
    rid = await s.o.accept(s.user, body(agent_id="progress"))
    with pytest.raises(AiError) as caught:
        await s.o.cancel(rid, UserContext(uuid4(), None, "other"))
    assert caught.value.code == ErrorCode.NOT_FOUND
    await s.o.run(rid)
    await s.o.cancel(rid, s.user)
    assert s.requests.rows[rid].state == "COMPLETED"
    s.o._billing.release.assert_not_awaited()


async def test_sweeper_fails_a_stale_request_exactly_once(setup):
    s = setup
    rid = await s.o.accept(s.user, body())
    s.requests.stale = [rid]
    assert await s.o.sweep_stale_requests() == 1
    assert await s.o.sweep_stale_requests() == 0
    assert s.requests.rows[rid].state == "FAILED"
    assert s.events[-1].event == "error"
    s.o._billing.release.assert_awaited_once_with("reservation", "STALE_REQUEST")
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0
    await s.o.run(rid)  # a late claim of a swept request does nothing
    assert s.requests.claims == 0


async def test_terminal_side_effects_run_even_when_the_event_cannot_be_published(setup):
    s = setup
    rid = await s.o.accept(s.user, body())
    s.o._events.publish.side_effect = RuntimeError("redis down")
    s.requests.stale = [rid]
    await s.o.sweep_stale_requests()
    s.o._billing.release.assert_awaited_once()
    s.o._usage_reporter.report.assert_awaited_once_with(rid, "STALE_REQUEST", trace_id=s.user.trace_id)
    s.o._events.close.assert_awaited_once_with(rid)
    assert s.redis.values[redis_keys.user_running(s.user.user_id)] == 0


# ---------- write actions: held, reviewed by the planner, released after the answer ----------


def proposing_agent(s, proposals):
    """planning proposes the next summary from proposals on each run; other agents only read."""
    instructions = []

    async def agent(task):
        ids = []
        if task.agent_id == "planning":
            instructions.append(task.instruction)
            ids = [s.actions.add(task.request_id, summary=proposals.pop(0))]
        return AgentResult(request_id=task.request_id, agent_run_id=task.agent_run_id, agent_id=task.agent_id,
                           status="SUCCEEDED", output={"summary": "ok"}, action_ids=ids)

    s.o._agents.run.side_effect = agent
    return instructions


def held_ids(state):
    return [action.action_id for action in state.held_actions]


async def test_kept_action_reaches_the_user_only_after_the_answer_is_saved(setup):
    s = setup
    proposing_agent(s, ["Create task Email login"])
    order = []
    s.o._synthesizer.run.side_effect = lambda **kw: order.append("synthesis") or "Answer"
    release = s.actions.release

    async def tracked_release(ids):
        order.append("release")
        return await release(ids)

    s.actions.release = tracked_release

    async def planner(state, meta):
        if not state.results:
            assert state.write_agents == {"planning"} and state.write_dispatches_left == 2
            return PlannerDecision([AgentDispatch("planning", "Draft the login task")])
        assert [a.summary for a in state.held_actions] == ["Create task Email login"]
        assert s.actions.rows[held_ids(state)[0]].status == "HELD"  # not visible while analysing
        return PlannerDecision(finish=True, reviews=[ActionReview(held_ids(state)[0], "KEEP")])

    s.o._planner.decide.side_effect = planner
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    [action_id] = s.actions.released
    assert order == ["synthesis", "release"]
    assert s.requests.rows[rid].result["actionIds"] == [str(action_id)]
    assert s.o._synthesizer.run.call_args.kwargs["actions"] == [
        {"summary": "Create task Email login", "status": "AWAITING_CONFIRMATION"}
    ]


async def test_withdrawn_action_is_reworked_with_the_reason_in_the_instruction(setup):
    s = setup
    instructions = proposing_agent(s, ["Create task SMS login", "Create task Email login"])
    reason = "The requirements document excludes SMS login this release"

    async def planner(state, meta):
        if not state.results:
            return PlannerDecision([AgentDispatch("planning", "Break down the login module")])
        if len(state.results) == 1:
            [sms] = held_ids(state)
            return PlannerDecision([AgentDispatch("planning", "Redo the breakdown")],
                                   reviews=[ActionReview(sms, "WITHDRAW", reason)])
        assert state.write_dispatches_left == 0
        return PlannerDecision(finish=True, reviews=[ActionReview(held_ids(state)[0], "KEEP")])

    s.o._planner.decide.side_effect = planner
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert reason not in instructions[0] and reason in instructions[1]
    assert "Create task SMS login" in instructions[1]
    statuses = sorted((row.summary, row.status) for row in s.actions.rows.values())
    assert statuses == [("Create task Email login", "PROPOSED"), ("Create task SMS login", "WITHDRAWN")]
    assert {"summary": "Create task SMS login", "status": "WITHDRAWN", "reason": reason} in (
        s.o._synthesizer.run.call_args.kwargs["actions"]
    )
    assert s.requests.rows[rid].state == "COMPLETED"


@pytest.mark.parametrize("decision", [
    PlannerDecision(finish=True),  # finishing with an unreviewed action
    PlannerDecision([AgentDispatch("planning", "Again")]),  # rework budget left, but last step
])
async def test_planner_that_skips_review_fails_the_request_and_nothing_is_released(setup, decision):
    s = setup
    proposing_agent(s, ["Create task A", "Create task B"])
    s.o._planner.decide.side_effect = [PlannerDecision([AgentDispatch("planning", "Draft")]), decision]
    rid = await s.o.accept(s.user, body())
    s.requests.rows[rid].budget["max_steps"] = 2
    await s.o.run(rid)
    assert s.requests.rows[rid].state == "FAILED"
    assert s.actions.released == []
    assert {row.status for row in s.actions.rows.values()} == {"WITHDRAWN"}


async def test_actions_left_unreviewed_when_analysis_stops_are_withdrawn(setup):
    s = setup
    proposing_agent(s, ["Create task A"])
    original = s.o._agents.run.side_effect

    async def agent(task):
        if task.agent_id == "risk":
            raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "model down")
        return await original(task)

    s.o._agents.run.side_effect = agent
    s.o._planner.decide.return_value = PlannerDecision([AgentDispatch("planning", "Draft"), AgentDispatch("risk", "Risk")])
    rid = await s.o.accept(s.user, body())
    await s.o.run(rid)
    assert s.requests.rows[rid].status == "PARTIAL"
    assert s.actions.released == []
    [(_, reason)] = s.actions.withdrawals
    assert "Not reviewed" in reason
    assert s.o._synthesizer.run.call_args.kwargs["actions"][0]["status"] == "WITHDRAWN"


async def test_direct_mode_releases_actions_without_planner_review(setup):
    s = setup
    proposing_agent(s, ["Create task A"])
    rid = await s.o.accept(s.user, body(agent_id="planning"))
    await s.o.run(rid)
    s.o._planner.decide.assert_not_awaited()
    assert len(s.actions.released) == 1


async def test_cancel_withdraws_actions_the_request_still_holds(setup):
    s = setup
    s.o._config = lease_config(s.o)
    proposing_agent(s, ["Create task A"])

    async def planner(state, meta):
        if state.results:
            await asyncio.Event().wait()  # still deciding when the user cancels
        return PlannerDecision([AgentDispatch("planning", "Draft")])

    s.o._planner.decide.side_effect = planner
    rid = await s.o.accept(s.user, body())
    run = asyncio.create_task(s.o.run(rid))
    while not s.actions.rows:
        await asyncio.sleep(0.01)
    await s.o.cancel(rid, s.user)
    with pytest.raises(asyncio.CancelledError):
        await asyncio.wait_for(run, timeout=3)
    [row] = s.actions.rows.values()
    assert row.status == "WITHDRAWN" and "cancelled" in row.reason
    assert s.actions.released == []
