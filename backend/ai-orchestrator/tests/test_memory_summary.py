"""Memory spec 12.2: the summary strategy against real PostgreSQL with a scripted model.

Needs TEST_DATABASE_URL (each test gets its own schema), like the other PostgreSQL tests.
"""

import asyncio
import json
import os
from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest
import pytest_asyncio
from sqlalchemy import select, text, update
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from ai_orchestrator.context.base import MemoryDeps, MemoryScope, TurnRecord
from ai_orchestrator.context.history import ACTION_RESULT_PREFIX
from ai_orchestrator.context.notes import HEADER
from ai_orchestrator.context.summary import (
    CONFLICT,
    ERROR,
    REJECTED,
    SKIPPED_BUSY,
    SKIPPED_NOTHING,
    SKIPPED_PAUSED,
    UPDATED,
    SummaryStrategy,
)
from ai_orchestrator.context.truncate import TruncateStrategy
from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.core.config_models import MemoryConfig
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.types import ModelCallMeta, ModelReply
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.persistence.models import AiRequest, Base, ConversationMemory, TraceStep, UsageRecord
from ai_orchestrator.persistence.repositories import Repositories
from ai_orchestrator.tracing.tracer import Tracer
from ai_orchestrator.usage.recorder import UsageRecorder
from ai_orchestrator.usage.reporter import build_usage_event
from ai_orchestrator.usage.stats import StatsQuery, UsageStats

SCHEMA = json.loads(
    (Path(__file__).parents[1] / "config" / "schemas" / "memory_notes.v1.json").read_text(encoding="utf-8")
)


@pytest_asyncio.fixture
async def sessions():
    url = os.environ.get("TEST_DATABASE_URL")
    if not url:
        pytest.skip("设置 TEST_DATABASE_URL 以运行真实 PostgreSQL 记忆测试")
    schema = "test_memory_" + uuid4().hex
    admin = create_async_engine(url)
    async with admin.begin() as connection:
        await connection.execute(text(f'CREATE SCHEMA "{schema}"'))
    engine = create_async_engine(url, connect_args={"server_settings": {"search_path": schema}})
    try:
        async with engine.begin() as connection:
            await connection.run_sync(Base.metadata.create_all)
        yield async_sessionmaker(engine, expire_on_commit=False)
    finally:
        await engine.dispose()
        async with admin.begin() as connection:
            await connection.execute(text(f'DROP SCHEMA "{schema}" CASCADE'))
        await admin.dispose()


class ScriptedModel:
    """Writes notes the way the prompt asks, deterministically: one topic per user turn.

    A user message starting with "Requirement:" becomes a general requirement. A turn that was not
    COMPLETED is INCOMPLETE. Action results are recorded as done with evidence ACTION_RESULT.
    replies can override the output of a call (by call number, from 1) to test the checks.
    """

    def __init__(self, replies=None, gate=None):
        self.calls = []
        self.replies = replies or {}
        self.gate = gate
        self.reject = AsyncMock()

    async def complete(self, role, messages, meta, *, tools=None, json_output=False):
        self.calls.append(SimpleNamespace(role=role, messages=messages, meta=meta, json_output=json_output))
        if self.gate is not None:
            await self.gate.wait()
        override = self.replies.get(len(self.calls))
        if isinstance(override, Exception):
            raise override
        if override is not None:
            return ModelReply("fake", override, usage=TokenUsage(output=1))
        payload = json.loads(messages[1].content)  # repairs append turns after it
        if "currentRequirements" in payload:  # standing requirements (memory spec 7.8)
            said = payload["userMessage"]
            add = [{"text": said.split("From now on", 1)[1].strip(" .,"), "quote": said}] \
                if "From now on" in said else []
            return ModelReply("fake", json.dumps({"add": add, "remove": []}), usage=TokenUsage(output=1))
        if "section" in payload:  # one section of an over-long message (memory spec 7.7)
            summary = f"Part {payload['section']} ({payload['source']}): " + " ".join(payload["mustKeep"])
            return ModelReply("fake", json.dumps({"summary": summary}), usage=TokenUsage(output=1))
        notes = payload["currentNotes"] or {"schemaVersion": 1, "generalRequirements": [], "topics": []}
        for turn in payload["newTurns"]:
            user = next((m["content"] for m in turn["messages"] if m["role"] == "USER"), None)
            results = [m["content"] for m in turn["messages"] if m["role"] == "ACTION_RESULT"]
            if user is None:
                title = "Late results"
                existing = [t for t in notes["topics"] if t["title"] == title]
                block = existing[0] if existing else {"title": title, "status": "DONE", "done": [],
                                                      "current": "", "pending": []}
                if not existing:
                    notes["topics"].append(block)
                block["done"] += [{"text": r, "evidence": "ACTION_RESULT"} for r in results]
                continue
            if user.startswith("Requirement:"):
                notes["generalRequirements"].append(user.removeprefix("Requirement:").strip())
            notes["topics"].append({
                "title": user[:80],
                "status": "IN_PROGRESS" if turn["requestStatus"] == "COMPLETED" else "INCOMPLETE",
                "done": [{"text": r, "evidence": "ACTION_RESULT"} for r in results],
                "current": f"Status {turn['requestStatus']}",
                "pending": [],
            })
        notes["removals"] = []
        return ModelReply("fake", json.dumps(notes, ensure_ascii=False), usage=TokenUsage(output=1))


class FakeRedis:
    """The three calls the fold marker uses: SET NX EX, EXISTS and the compare-and-delete script."""

    def __init__(self):
        self.values = {}

    async def set(self, key, value, nx=False, ex=None):
        if nx and key in self.values:
            return None
        self.values[key] = value
        return True

    async def exists(self, key):
        return int(key in self.values)

    async def eval(self, script, numkeys, key, token):
        if self.values.get(key) == token:
            del self.values[key]
            return 1
        return 0


BIG = "x" * 2000  # about 500 tokens
BUDGET = 2500  # trigger 2000, target 1500 with the default 0.8 / 0.6


def cfg(**changes):
    """Notes capped at 400 tokens, so a fold leaves raw messages up to 1500 - 400 = 1100 tokens."""
    return MemoryConfig(**{"notes_max_tokens": 400, **changes})


class World:
    def __init__(self, sessions, model=None, config=None, redis=None, requirements=False):
        self.sessions = sessions
        self.repos = Repositories.create(sessions)
        self.model = model or ScriptedModel()
        self.user, self.workspace, self.project = uuid4(), uuid4(), uuid4()
        self.conversation_id = None
        self.requests = []
        self.strategy = SummaryStrategy(MemoryDeps(
            messages=self.repos.conversations, memories=self.repos.memories, requests=self.repos.requests,
            models=self.model, tracer=Tracer(self.repos.trace), config=config or cfg(),
            prompt="Fold the turns into the notes.", prompt_version="memory.v2.md", schema=SCHEMA, redis=redis,
            condensed=self.repos.condensed, condense_prompt="Condense the section.",
            requirements_prompt="Keep the standing requirements." if requirements else None,
        ))

    async def turn(self, question, answer="Answer", *, state="COMPLETED", action_result=None):
        admitted = await self.repos.requests.admit(
            client_request_id=uuid4(), user_id=self.user, workspace_id=self.workspace, project_id=self.project,
            conversation_id=self.conversation_id, message=question, message_tokens=5, task_id=None,
            requested_agent_id=None, budget={},
        )
        request = admitted.request
        self.conversation_id = request.conversation_id
        self.requests.append(request)
        if answer is not None and state == "COMPLETED":
            await self.repos.conversations.add_message(
                conversation_id=self.conversation_id, workspace_id=self.workspace, role="ASSISTANT",
                content=answer, tokens=5, request_id=request.id,
            )
        if action_result is not None:
            await self.action_result(request, action_result)
        await self.set_state(request, state)
        return request

    async def action_result(self, request, content):
        await self.repos.conversations.add_message(
            conversation_id=self.conversation_id, workspace_id=self.workspace, role="ACTION_RESULT",
            content=content, tokens=5, request_id=request.id,
        )

    async def set_state(self, request, state):
        async with self.sessions() as session, session.begin():
            await session.execute(update(AiRequest).where(AiRequest.id == request.id).values(state=state))

    def scope(self, request=None, **changes):
        request = request or self.requests[-1]
        fields = {
            "conversation_id": self.conversation_id, "user_id": self.user, "workspace_id": self.workspace,
            "project_id": self.project, "request_id": request.id, "started_at": request.started_at,
            "trace_id": "trace-test",
        }
        fields.update(changes)
        return MemoryScope(**fields)

    async def fold(self, budget=BUDGET):
        return await self.strategy.fold(self.scope(), budget)

    async def outcomes(self, budget=BUDGET):
        return [result.outcome for result in await self.fold(budget)]

    async def row(self):
        return await self.repos.memories.raw(self.conversation_id)

    async def notes(self):
        row = await self.row()
        return row.notes if row is not None and row.version > 0 else None


async def test_under_the_trigger_never_calls_the_model(sessions):
    w = World(sessions)
    for n in range(3):
        await w.turn(f"Question {n}", BIG)  # about 1515 tokens in all, under 2000
        assert await w.outcomes() == [SKIPPED_NOTHING]
    assert w.model.calls == [] and await w.row() is None


async def test_over_the_trigger_folds_the_oldest_turns_down_to_the_target(sessions):
    w = World(sessions)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)  # about 505 tokens per turn, 2525 in all
    results = await w.fold()
    assert [r.outcome for r in results] == [UPDATED] and results[0].to_version == 1
    call = w.model.calls[0]
    assert call.role == "memory" and call.json_output and call.meta.billable is False
    assert call.meta.request_id == w.requests[-1].id
    payload = json.loads(call.messages[-1].content)
    assert payload["currentNotes"] is None and payload["mustKeep"] == []
    # 2525 -> fold until at most 1500 remain: three whole turns
    assert [m["content"] for t in payload["newTurns"] for m in t["messages"] if m["role"] == "USER"] == [
        "Question 0", "Question 1", "Question 2"]
    row = await w.row()
    assert row.version == 1 and row.failure_count == 0 and "removals" not in row.notes
    messages = await w.repos.conversations.messages_after(w.conversation_id, None)
    assert (row.covered_until_at, row.covered_until_id) == (messages[5].created_at, messages[5].id)
    assert await w.outcomes() == [SKIPPED_NOTHING]  # back under the trigger

    # The next request sees the notes plus the turns not yet in them, never its own message.
    nxt = await w.turn("Question 5", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    assert ctx.notes.startswith(HEADER) and "Topic: Question 0 [IN_PROGRESS]" in ctx.notes
    assert ctx.notes_version == 1 and ctx.dropped_messages == 0
    assert [m.content for m in ctx.recent] == ["Question 3", BIG, "Question 4", BIG]
    steps = await trace_steps(sessions)
    update_step = next(s for s in steps if s.kind == "MEMORY_UPDATE" and s.output["outcome"] == UPDATED)
    assert update_step.input["fromVersion"] is None and update_step.output["toVersion"] == 1
    assert update_step.input["triggerTokens"] == 2000 and update_step.input["targetTokens"] == 1500
    assert update_step.input["totalTokens"] > 2000 and update_step.input["batchTokens"] > 1000
    assert update_step.prompt_version == "memory.v2.md"


async def test_every_turn_is_always_in_the_notes_or_on_the_whiteboard(sessions):
    w = World(sessions)
    await w.turn("Requirement: Keep answers short", BIG)
    first = await w.turn("Assign task #482 to Alice", "I prepared the change; please confirm")
    late_added = False
    for n in range(12):
        await w.turn(f"Question {n}", BIG)
        if n == 3:
            await w.action_result(first, "Task #482 assignee changed to Alice")  # confirmed late
            late_added = True
        await w.fold()
        nxt = await w.turn(f"Check {n}", answer=None, state="RUNNING")
        ctx = await w.strategy.build(w.scope(nxt), BUDGET)
        await w.set_state(nxt, "CANCELLED")
        seen = (ctx.notes or "") + "\n".join(m.content for m in ctx.recent)
        for question in ["Keep answers short", "Assign task #482 to Alice", *(f"Question {k}" for k in range(n + 1))]:
            assert question in seen, (n, question)
        if late_added:
            assert "Task #482 assignee changed to Alice" in seen
        assert ctx.dropped_messages == 0
    notes = await w.notes()
    assert notes["generalRequirements"] == ["Keep answers short"]
    late = [t for t in notes["topics"] if t["title"] == "Late results"]
    assert late and late[0]["done"] == [{"text": "Task #482 assignee changed to Alice", "evidence": "ACTION_RESULT"}]


async def test_cancelled_turn_is_recorded_incomplete(sessions):
    w = World(sessions)
    await w.turn("How much budget is left?", state="CANCELLED")
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    await w.fold()
    payload = json.loads(w.model.calls[0].messages[-1].content)
    assert payload["newTurns"][0] == {
        "requestStatus": "CANCELLED", "messages": [{"role": "USER", "content": "How much budget is left?"}]}
    assert (await w.notes())["topics"][0]["status"] == "INCOMPLETE"


async def test_a_backlog_is_folded_under_the_target_in_one_go(sessions):
    w = World(sessions)
    for n in range(8):
        await w.turn(f"Question {n}", BIG)  # about 4040 tokens
    assert await w.outcomes() == [UPDATED] and len(w.model.calls) == 1
    payload = json.loads(w.model.calls[0].messages[-1].content)
    assert len(payload["newTurns"]) == 6  # whole turns until at most 1100 raw tokens remain
    row = await w.row()
    nxt = await w.turn("Next", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    assert row.notes_tokens + ctx_tokens(ctx) <= 1500  # the whiteboard ends under 60%


def ctx_tokens(ctx):
    return sum(m.tokens for m in ctx.recent)


async def test_must_keep_ids_reach_the_model_and_a_missing_one_is_rejected(sessions):
    w = World(sessions)
    await w.turn("Create a task", "Created", action_result="Created task #495")
    for n in range(4):
        await w.turn(f"Question {n}", BIG)
    drop = json.dumps({"schemaVersion": 1, "generalRequirements": [], "topics": [
        {"title": "Create a task", "status": "DONE", "done": [], "current": "", "pending": []}]})
    model = w.model
    model.replies = {1: drop}
    assert await w.outcomes() == [UPDATED]
    payload = json.loads(model.calls[0].messages[1].content)
    assert payload["mustKeep"] == ["#495"]
    assert '"#495" from the new turns is missing' in model.calls[1].messages[-1].content
    assert "#495" in json.dumps(await w.notes())


async def test_rejected_output_keeps_old_notes_and_next_turn_retries(sessions):
    model = ScriptedModel(replies={1: "not json", 2: '{"schemaVersion": 1}', 3: "```\n[]\n```"})
    w = World(sessions, model)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    [result] = await w.fold()
    assert result.outcome == REJECTED and "one JSON object" in result.reason
    assert len(model.calls) == 3 and model.reject.await_count == 3  # 1 attempt + 2 repairs
    assert "rejected" in model.calls[1].messages[-1].content
    row = await w.row()
    assert row.version == 0 and row.covered_until_id is None and row.failure_count == 1 and row.last_error
    # The answer path still works: no notes, all the raw history, nothing dropped.
    ctx = await w.strategy.build(w.scope(await w.turn("Question 5", answer=None, state="RUNNING")), BUDGET)
    assert ctx.notes is None and len(ctx.recent) == 10 and ctx.dropped_messages == 0
    await w.set_state(w.requests[-1], "COMPLETED")
    assert await w.outcomes() == [UPDATED]
    row = await w.row()
    assert row.version == 1 and row.failure_count == 0 and row.last_error is None


async def test_content_rejection_is_repaired_on_the_second_attempt(sessions):
    bad = json.dumps({"schemaVersion": 1, "generalRequirements": [], "topics": [
        {"title": "Task #999", "status": "IN_PROGRESS", "done": [], "current": "", "pending": []}]})
    model = ScriptedModel(replies={1: bad})
    w = World(sessions, model)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    assert await w.outcomes() == [UPDATED]
    assert '"#999" does not appear' in model.calls[1].messages[-1].content


async def test_failures_are_recorded_and_the_breaker_pauses_then_retries(sessions, caplog):
    model = ScriptedModel(replies={1: AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "down")})
    w = World(sessions, model, cfg(failure_warn_after=2, breaker_after=2, timeout_seconds=1))
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    assert await w.outcomes() == [ERROR]
    model.gate = asyncio.Event()  # never set: the update hangs until the timeout
    await w.strategy.after_turn(TurnRecord(w.scope(), "CHAT", "SUCCEEDED", BUDGET))
    row = await w.row()
    assert row.failure_count == 2 and row.last_error == "timeout" and row.version == 0
    assert "memory_update_failing" in caplog.text
    calls = len(model.calls)
    assert await w.outcomes() == [SKIPPED_PAUSED] and len(model.calls) == calls  # resting: no model call
    async with sessions() as session, session.begin():
        await session.execute(update(ConversationMemory).where(
            ConversationMemory.conversation_id == w.conversation_id).values(updated_at=text("now() - interval '601 seconds'")))
    model.gate = None
    assert await w.outcomes() == [UPDATED]


async def test_concurrent_updates_advance_the_version_once_and_lose_nothing(sessions):
    gate = asyncio.Event()
    model = ScriptedModel(gate=gate)
    w = World(sessions, model)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    first = asyncio.create_task(w.fold())
    second = asyncio.create_task(w.fold())
    while len(model.calls) < 2:
        await asyncio.sleep(0.01)
    gate.set()
    outcomes = sorted([(await first)[0].outcome, (await second)[0].outcome])
    assert outcomes == sorted([UPDATED, CONFLICT])  # without Redis the version check alone keeps it safe
    assert (await w.row()).version == 1
    for n in range(5, 9):
        await w.turn(f"Question {n}", BIG)
    assert UPDATED in await w.outcomes()
    titles = [t["title"] for t in (await w.notes())["topics"]]
    assert titles[:3] == ["Question 0", "Question 1", "Question 2"] and len(titles) == len(set(titles))


async def test_the_fold_marker_runs_one_fold_at_a_time_and_build_waits_for_it(sessions):
    gate = asyncio.Event()
    redis = FakeRedis()
    w = World(sessions, ScriptedModel(gate=gate), cfg(wait_seconds=5), redis=redis)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    running = asyncio.create_task(w.fold())
    while not w.model.calls:
        await asyncio.sleep(0.01)
    assert redis_keys.memory_fold(w.conversation_id) in redis.values
    assert await w.outcomes() == [SKIPPED_BUSY]  # a second fold of the same conversation stays out
    nxt = await w.turn("Question 5", answer=None, state="RUNNING")
    building = asyncio.create_task(w.strategy.build(w.scope(nxt), BUDGET))
    await asyncio.sleep(0.6)
    assert not building.done()  # waiting for the fold
    gate.set()
    assert [r.outcome for r in await running] == [UPDATED]
    ctx = await building
    assert ctx.notes_version == 1 and redis.values == {}  # it saw the new notes; the marker is gone
    steps = [s for s in await trace_steps(sessions) if s.kind == "MEMORY_BUILD"]
    assert steps[-1].output["waitedMs"] >= 500


async def test_build_stops_waiting_after_wait_seconds(sessions, caplog):
    redis = FakeRedis()
    w = World(sessions, config=cfg(wait_seconds=0.6), redis=redis)
    nxt = await w.turn("Question", answer=None, state="RUNNING")
    redis.values[redis_keys.memory_fold(w.conversation_id)] = "stuck"
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    assert ctx.notes is None and "memory_build_wait_timeout" in caplog.text


async def test_other_users_scope_gets_no_notes(sessions):
    w = World(sessions)
    for n in range(5):
        await w.turn(f"Question {n}", BIG)
    await w.fold()
    assert await w.repos.memories.get(w.scope()) is not None
    stranger = w.scope(user_id=uuid4())
    assert await w.repos.memories.get(stranger) is None
    ctx = await w.strategy.build(stranger, BUDGET)
    assert ctx.notes is None
    with pytest.raises(AiError) as caught:  # admission refuses someone else's conversation
        await w.repos.requests.admit(
            client_request_id=uuid4(), user_id=uuid4(), workspace_id=w.workspace, project_id=w.project,
            conversation_id=w.conversation_id, message="hi", message_tokens=1, task_id=None,
            requested_agent_id=None, budget={},
        )
    assert caught.value.code == ErrorCode.PROJECT_FORBIDDEN


async def test_build_keeps_the_latest_turn_whole_and_applies_the_hard_limit(sessions, caplog):
    w = World(sessions, config=cfg(hard_limit_tokens=1200))
    for n in range(3):
        await w.turn(f"Question {n}", BIG)
    nxt = await w.turn("Next", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), 800)
    # 1515 tokens: over the 800 budget is fine, over the 1200 hard limit drops the oldest whole turn
    assert [m.content for m in ctx.recent] == ["Question 1", BIG, "Question 2", BIG] and ctx.dropped_messages == 2
    assert "memory_build_over_hard_limit" in caplog.text
    huge = "y" * 8000  # about 2000 tokens on its own
    await w.set_state(nxt, "CANCELLED")
    await w.turn("Huge", huge)
    last = await w.turn("After", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(last), 800)
    assert ctx.recent[0].content == "Huge" and ctx.recent[1].content == huge  # whole: never cut
    small = w.strategy.trim(ctx, 10)  # notes would be over their share; there are none here
    assert small.notes is None


async def test_standing_requirement_is_picked_up_right_after_its_turn(sessions):
    w = World(sessions, requirements=True)
    await w.turn("Hello. From now on keep answers short.")
    assert await w.outcomes() == [SKIPPED_NOTHING]  # nothing to fold, but the requirement is in
    row = await w.row()
    assert row.notes["generalRequirements"] == ["keep answers short"] and row.version == 1
    assert row.covered_until_id is None  # the cursor did not move: the turn is still raw
    await w.turn("How many tasks are open?")
    await w.fold()
    assert (await w.row()).version == 1  # an ordinary question writes nothing
    nxt = await w.turn("Next", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    assert ctx.notes.startswith(HEADER) and "keep answers short" in ctx.notes
    steps = [s.output for s in await trace_steps(sessions) if s.kind == "MEMORY_REQUIREMENTS"]
    assert steps[0]["outcome"] == "UPDATED" and steps[0]["add"][0]["quote"] == "Hello. From now on keep answers short."
    assert steps[1]["outcome"] == "NONE"


async def test_a_made_up_requirement_quote_is_rejected(sessions):
    fake = json.dumps({"add": [{"text": "Answer in French", "quote": "answer in French"}], "remove": []})
    w = World(sessions, ScriptedModel(replies={1: fake, 2: fake, 3: fake}), requirements=True)
    await w.turn("How many tasks are open?")
    await w.fold()
    assert await w.row() is None  # nothing written
    step = next(s for s in await trace_steps(sessions) if s.kind == "MEMORY_REQUIREMENTS")
    assert step.output["outcome"] == "REJECTED" and "not copied exactly" in step.output["reason"]


def report(prefix, count):
    return "\n\n".join(f"{prefix} #{100 + n} is blocked and due 2026-11-{10 + n % 18}. " + "detail " * 70
                        for n in range(count))


async def test_huge_latest_turn_is_condensed_and_never_cut(sessions):
    # hard limit 3000 - notes 400: a turn over 2600 tokens is huge; sections of about 400 tokens
    w = World(sessions, config=cfg(hard_limit_tokens=3000, segment_tokens=400, segment_summary_tokens=120))
    huge = report("Task", 30)  # about 4400 tokens
    await w.turn("List every blocked task", huge)
    await w.fold()
    nxt = await w.turn("Which one is due first?", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    answer = ctx.recent[1].content
    assert answer.startswith("This message was too long") and ctx.dropped_messages == 0
    for n in range(30):
        assert f"#{100 + n}" in answer  # every ID survived, section by section
    assert "omitted" not in answer
    steps = [s.output for s in await trace_steps(sessions) if s.kind == "MEMORY_CONDENSE"]
    assert steps == [{"outcome": "CONDENSED", "tokens": steps[0]["tokens"], "segments": steps[0]["segments"]}]
    assert steps[0]["segments"] > 5


async def test_when_condensing_fails_the_latest_turn_goes_in_whole(sessions):
    bad = json.dumps({"summary": ""})
    w = World(sessions, ScriptedModel(replies={n: bad for n in range(1, 50)}),
              cfg(hard_limit_tokens=3000, segment_tokens=400, segment_summary_tokens=120, condense_parallel=1))
    huge = report("Task", 30)
    await w.turn("List every blocked task", huge)
    await w.fold()
    nxt = await w.turn("Which one is due first?", answer=None, state="RUNNING")
    ctx = await w.strategy.build(w.scope(nxt), BUDGET)
    assert ctx.recent[1].content == huge  # the original, whole: never truncated


async def test_a_big_turn_is_condensed_before_it_is_folded(sessions):
    # big turn: 2500 x 0.6 - 400 = 1100 tokens
    w = World(sessions, config=cfg(segment_tokens=300, segment_summary_tokens=100))
    await w.turn("Show the risk report", report("Risk", 10))  # about 1340 tokens
    await w.turn("Question 1", BIG)
    await w.turn("Question 2", BIG)
    assert UPDATED in await w.outcomes()
    fold_call = next(c for c in w.model.calls if "currentNotes" in json.loads(c.messages[1].content))
    first = json.loads(fold_call.messages[1].content)["newTurns"][0]["messages"][1]["content"]
    assert first.startswith("This message was too long")  # the fold read the condensed version
    assert "#100" in first and (await w.row()).version == 1


async def test_truncate_build_matches_the_old_history_rules(sessions):
    w = World(sessions)
    for n in range(4):
        await w.turn(f"Question {n}", f"Answer {n}")
    await w.action_result(w.requests[0], "Done")
    nxt = await w.turn("Now", answer=None, state="RUNNING")
    strategy = TruncateStrategy(SimpleNamespace(messages=w.repos.conversations))
    ctx = await strategy.build(w.scope(nxt), 4000)
    assert ctx.notes is None
    assert [m.content for m in ctx.recent] == [
        "Question 0", "Answer 0", "Question 1", "Answer 1", "Question 2", "Answer 2", "Question 3", "Answer 3",
        ACTION_RESULT_PREFIX + "Done",
    ]
    assert [m.role for m in ctx.recent][-1] == "assistant"
    await strategy.after_turn(TurnRecord(w.scope(nxt), None, "SUCCEEDED", 4000))  # does nothing


async def test_every_memory_model_call_is_recorded_with_its_tokens_and_purpose(sessions):
    w = World(sessions, config=cfg(segment_tokens=300, segment_summary_tokens=100), requirements=True)
    w.strategy._deps = replace(w.strategy._deps, models=RecordingModel(w.model, UsageRecorder(w.repos.usage)))
    await w.turn("From now on keep answers short.", report("Risk", 10))  # big: condensed before its fold
    await w.turn("Question 1", BIG)
    await w.turn("Question 2", BIG)
    await w.fold()
    async with sessions() as session:
        rows = list(await session.scalars(select(UsageRecord)))
    purposes = sorted({row.dimensions["purpose"] for row in rows})
    assert purposes == ["MEMORY_CONDENSE", "MEMORY_FOLD", "MEMORY_REQUIREMENTS"]
    assert all(row.dimensions["billable"] is False and row.output_tokens == 7 for row in rows)
    assert len(rows) == len(w.model.calls)  # one row per model call, repairs included
    today = datetime.now(UTC).date()
    from zoneinfo import ZoneInfo
    stats = UsageStats(sessions)
    assert (await stats.summary(StatsQuery(w.workspace, w.user, today, today, ZoneInfo("UTC")))).tokens.output == 0


class RecordingModel:
    """Wraps the scripted model and writes usage the way ModelGateway does."""

    def __init__(self, inner, recorder):
        self.inner, self.recorder = inner, recorder

    async def complete(self, role, messages, meta, *, tools=None, json_output=False):
        reply = await self.inner.complete(role, messages, meta, tools=tools, json_output=json_output)
        await self.recorder.record_model_call(meta, model="deepseek/deepseek-flash", tokens=TokenUsage(output=7),
                                              latency_ms=1, status="SUCCEEDED")
        return reply

    async def reject(self, reply, reason):
        await self.inner.reject(reply, reason)


async def test_memory_usage_is_not_billable(sessions):
    w = World(sessions)
    request = await w.turn("Question")
    recorder = UsageRecorder(w.repos.usage)
    base = ModelCallMeta(request.id, w.user, w.workspace, w.project)
    await recorder.record_model_call(base, model="deepseek/x", tokens=TokenUsage(output=10), latency_ms=1,
                                     status="SUCCEEDED")
    await recorder.record_model_call(ModelCallMeta(request.id, w.user, w.workspace, w.project, billable=False),
                                     model="deepseek/x", tokens=TokenUsage(output=1000), latency_ms=1,
                                     status="SUCCEEDED")
    async with sessions() as session:
        records = list(await session.scalars(select(UsageRecord).order_by(UsageRecord.output_tokens)))
        stored = await session.get(AiRequest, request.id)
    assert records[1].dimensions == {"billable": False}
    event = build_usage_event(stored, records, capability="AI_REQUEST", termination_reason="ANSWER_SAVED")
    assert event.totals.output == 10 and len(event.steps) == 1
    today = datetime.now(UTC).date()
    from zoneinfo import ZoneInfo
    query = StatsQuery(w.workspace, w.user, today, today, ZoneInfo("UTC"))
    stats = UsageStats(sessions)
    assert (await stats.summary(query)).tokens.output == 10
    assert (await stats.summary(query)).model_calls == 1
    assert (await stats.requests(query, page=1, size=10)).items[0].tokens.output == 10
    assert sum(item.tokens.output for item in (await stats.breakdown(query, "model")).items) == 10


async def trace_steps(sessions):
    async with sessions() as session:
        return list(await session.scalars(select(TraceStep).order_by(TraceStep.id)))
