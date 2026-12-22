"""Memory system phase 1: topic notes plus the turns not yet in them, verbatim (memory spec sections 6 and 7).

The "whiteboard" is what the model sees of earlier turns: the notes plus the messages after their cursor.

- build (before the answer): waits for a fold of the same conversation that is still running, then reads
  the notes and the messages after the cursor; no model call. Everything is kept up to the hard limit.
- trim (after intent picks a mode): the same rules again, without reading the database or waiting.
- after_turn (after a COMPLETED turn, in the background): once the whiteboard passes fold_trigger x budget,
  folds whole turns, oldest first, until it is under fold_target x budget, in one checked model call.
  Any failure leaves the old notes and cursor untouched and is retried after the next turn (or after
  the breaker's cooldown); it never affects the answer.

The messages table stays the only source of truth; the notes can be rebuilt from it.
"""

import asyncio
import json
import logging
import time
import uuid
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from typing import Any

from jsonschema import Draft202012Validator

from ai_orchestrator.context.base import (
    MemoryContext,
    MemoryDeps,
    MemoryScope,
    TurnRecord,
    context_strategies,
)
from ai_orchestrator.context.condense import CondenseFailed, condense_text, source_of
from ai_orchestrator.context.history import (
    StoredMessage,
    fit_whiteboard,
    message_tokens,
    plan_fold,
    split_turns,
    to_history,
    turn_spans,
    visible_before,
)
from ai_orchestrator.context.notes import (
    Limits,
    check_content,
    check_format,
    must_keep,
    normalize_doc,
    notes_tokens,
    parse,
    render_within,
    without_removals,
)
from ai_orchestrator.context.requirements import apply_change, extract
from ai_orchestrator.core.tokens import estimate_tokens
from ai_orchestrator.model_gateway.checked import complete_checked
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply
from ai_orchestrator.orchestration.state_machine import TERMINAL
from ai_orchestrator.persistence import redis_keys
from ai_orchestrator.persistence.repositories.condensed import Condensed
from ai_orchestrator.persistence.repositories.memories import Cursor, MemoryRow
from ai_orchestrator.tracing.tracer import clip, describe

log = logging.getLogger(__name__)

UPDATED = "UPDATED"
SKIPPED_NOTHING = "SKIPPED_NOTHING"
SKIPPED_BUSY = "SKIPPED_BUSY"
SKIPPED_PAUSED = "SKIPPED_PAUSED"
CONFLICT = "CONFLICT"
REJECTED = "REJECTED"
ERROR = "ERROR"

# Integration-event outcomes are a fixed set shared with billing; the precise outcome is in detail.
EVENT_OUTCOME = {
    UPDATED: "OK", SKIPPED_NOTHING: "OK", SKIPPED_BUSY: "OK", SKIPPED_PAUSED: "OK",
    CONFLICT: "RETRY", REJECTED: "REJECTED", ERROR: "ERROR",
}
STEP_STATUS = {REJECTED: "REJECTED", ERROR: "FAILED"}

FEEDBACK = (
    "Your notes were rejected: {reason}. Return the complete corrected notes as one JSON object only, "
    "with the same fields as before."
)
# usage_records.dimensions.purpose of the three kinds of memory model calls (memory spec 7.6)
PURPOSE_FOLD = "MEMORY_FOLD"
PURPOSE_CONDENSE = "MEMORY_CONDENSE"
PURPOSE_REQUIREMENTS = "MEMORY_REQUIREMENTS"
POLL_SECONDS = 0.5  # how often build looks at the fold marker while waiting
# Delete the fold marker only if it is still ours: a marker that expired and was taken by another fold stays.
RELEASE_SCRIPT = 'if redis.call("get", KEYS[1]) == ARGV[1] then return redis.call("del", KEYS[1]) else return 0 end'


@dataclass
class FoldResult:
    outcome: str
    from_version: int | None = None
    to_version: int | None = None
    reason: str | None = None
    notes: dict[str, Any] | None = None


@context_strategies.register("summary")
class SummaryStrategy:
    def __init__(self, deps: MemoryDeps) -> None:
        if deps.prompt is None or deps.schema is None:
            raise ValueError("summary context strategy needs prompts.memory and the notes schema")
        self._deps = deps
        self._config = deps.config
        self._validator = Draft202012Validator(deps.schema)
        self._limits = Limits.from_config(deps.config)

    # ---------- before the answer ----------

    async def build(self, scope: MemoryScope, token_budget: int) -> MemoryContext:
        started = time.monotonic()
        waited_ms = await self._wait_for_fold(scope)
        row = await self._read_notes(scope)
        rows = await self._deps.messages.messages_after(
            scope.conversation_id, row.cursor if row else None,
            before=scope.started_at, limit=self._config.max_fold_messages, newest=True,
        )
        visible = visible_before(rows, scope)
        condensed = await self._condensed_for(scope, visible)
        candidates = tuple(to_history(item, condensed.get(item.id)) for item in visible)
        ctx = self.trim(
            MemoryContext(
                None, [], notes_version=row.version if row and row.notes is not None else None,
                notes_doc=row.notes if row else None, candidates=candidates,
            ),
            token_budget,
        )
        detail = {
            "conversationId": str(scope.conversation_id),
            "notesVersion": ctx.notes_version,
            "cursor": _cursor_json(row.cursor if row else None),
            "budget": token_budget,
            "hardLimit": self._hard_limit(token_budget),
            "notesTokens": estimate_tokens(ctx.notes) if ctx.notes else 0,
            "recentCount": len(ctx.recent),
            "recentTokens": sum(item.tokens for item in ctx.recent),
            "droppedMessages": ctx.dropped_messages,
            "waitedMs": waited_ms,
        }
        step = await self._deps.tracer.begin(
            scope.request_id, "MEMORY_BUILD", "memory", nest=False,
            input={key: detail[key] for key in ("conversationId", "notesVersion", "cursor", "budget", "hardLimit")},
        )
        step.output = {
            key: detail[key] for key in ("notesTokens", "recentCount", "recentTokens", "droppedMessages", "waitedMs")
        }
        await self._deps.tracer.end(step)
        self._event("orch.memory.build", "OK", scope, detail, started)
        if ctx.dropped_messages:
            log.warning("memory_build_over_hard_limit request_id=%s conversation_id=%s traceId=%s dropped=%d",
                        scope.request_id, scope.conversation_id, scope.trace_id, ctx.dropped_messages)
        log.info("memory_build request_id=%s conversation_id=%s traceId=%s notes_version=%s recent=%d dropped=%d",
                 scope.request_id, scope.conversation_id, scope.trace_id, ctx.notes_version,
                 len(ctx.recent), ctx.dropped_messages)
        return ctx

    def trim(self, ctx: MemoryContext, token_budget: int) -> MemoryContext:
        """Notes first (at most notes_share of the budget), then every raw turn up to the hard limit."""
        notes, used = render_within(ctx.notes_doc, int(token_budget * self._config.notes_share))
        recent, dropped = fit_whiteboard(
            ctx.candidates, max(0, self._hard_limit(token_budget) - used), self._config.min_recent_turns,
        )
        return replace(ctx, notes=notes, recent=recent, dropped_messages=dropped)

    def _hard_limit(self, token_budget: int) -> int:
        return max(self._config.hard_limit_tokens, token_budget)

    async def _wait_for_fold(self, scope: MemoryScope) -> int:
        """While a fold of this conversation runs, wait for it (at most wait_seconds); returns the milliseconds waited."""
        redis = self._deps.redis
        if redis is None or self._config.wait_seconds <= 0:
            return 0
        started = time.monotonic()
        key = redis_keys.memory_fold(scope.conversation_id)
        try:
            while await redis.exists(key):
                if time.monotonic() - started >= self._config.wait_seconds:
                    log.warning("memory_build_wait_timeout request_id=%s conversation_id=%s traceId=%s",
                                scope.request_id, scope.conversation_id, scope.trace_id)
                    break
                await asyncio.sleep(POLL_SECONDS)
        except Exception:  # Redis down: answer with the notes as they are
            log.exception("memory_build fold marker unreadable request_id=%s conversation_id=%s",
                          scope.request_id, scope.conversation_id)
        return int((time.monotonic() - started) * 1000)

    async def _read_notes(self, scope: MemoryScope) -> MemoryRow | None:
        """A failed read degrades to no notes (truncate behaviour) instead of failing the answer."""
        try:
            return await self._deps.memories.get(scope)
        except Exception:
            log.exception("memory_build notes unreadable request_id=%s conversation_id=%s",
                          scope.request_id, scope.conversation_id)
            return None

    # ---------- after the answer ----------

    async def after_turn(self, turn: TurnRecord) -> None:
        """Never raises (except cancellation at shutdown, which loses nothing: the next turn retries)."""
        scope = turn.scope
        try:
            async with asyncio.timeout(self._config.timeout_seconds):
                await self.fold(scope, turn.token_budget)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # fold() handles its own failures; this is the timeout or a bug
            log.exception("memory_update failed request_id=%s conversation_id=%s traceId=%s",
                          scope.request_id, scope.conversation_id, scope.trace_id)
            await self._record_failure(scope, describe(exc) if not isinstance(exc, TimeoutError) else "timeout")

    async def fold(self, scope: MemoryScope, token_budget: int) -> list[FoldResult]:
        """One memory update (memory spec 7.2): breaker, fold marker, then the fold (normally one model call)."""
        row = await self._deps.memories.get(scope)
        if self._paused(row):
            return [await self._skip(scope, SKIPPED_PAUSED, row)]
        token = await self._acquire(scope)
        if token is None:
            return [await self._skip(scope, SKIPPED_BUSY, row)]
        try:
            await self._extract_requirements(scope)
            await self._condense_latest(scope, token_budget)
            results: list[FoldResult] = []
            while True:
                result = await self._fold_once(scope, token_budget, first=not results)
                if result is None:
                    break
                results.append(result)
                if result.outcome != UPDATED:
                    break
            return results
        finally:
            await self._release(scope, token)

    def _paused(self, row: MemoryRow | None) -> bool:
        """Circuit breaker (memory spec 8.4): after breaker_after failures in a row, rest for the cooldown."""
        if row is None or row.failure_count < self._config.breaker_after or row.updated_at is None:
            return False
        return (datetime.now(UTC) - row.updated_at).total_seconds() < self._config.breaker_cooldown_seconds

    async def _acquire(self, scope: MemoryScope) -> str | None:
        """Hang the fold marker; None if another fold of this conversation holds it. "" means no marker (no Redis)."""
        redis = self._deps.redis
        if redis is None:
            return ""
        token = uuid.uuid4().hex
        try:
            taken = await redis.set(
                redis_keys.memory_fold(scope.conversation_id), token, nx=True, ex=self._config.timeout_seconds,
            )
        except Exception:  # without Redis the version check still keeps concurrent folds safe
            log.exception("memory_update fold marker not set conversation_id=%s", scope.conversation_id)
            return ""
        return token if taken else None

    async def _release(self, scope: MemoryScope, token: str) -> None:
        redis = self._deps.redis
        if redis is None or not token:
            return
        try:
            await redis.eval(RELEASE_SCRIPT, 1, redis_keys.memory_fold(scope.conversation_id), token)
        except Exception:  # the marker expires after timeout_seconds anyway
            log.exception("memory_update fold marker not released conversation_id=%s", scope.conversation_id)

    async def _skip(self, scope: MemoryScope, outcome: str, row: MemoryRow | None) -> FoldResult:
        started = time.monotonic()
        result = FoldResult(outcome, row.version if row else None)
        async with self._deps.tracer.step(
            scope.request_id, "MEMORY_UPDATE", self._config.model_role,
            prompt_version=self._deps.prompt_version,
            input={"fromVersion": result.from_version, "failureCount": row.failure_count if row else 0},
        ) as step:
            step.output = {"outcome": outcome, "toVersion": None, "reason": None, "notes": None}
        self._event("orch.memory.update", EVENT_OUTCOME[outcome], scope, {
            "outcome": outcome, "fromVersion": result.from_version, "toVersion": None, "foldMessages": 0, "reason": None,
        }, started)
        log.info("memory_update request_id=%s conversation_id=%s traceId=%s outcome=%s",
                 scope.request_id, scope.conversation_id, scope.trace_id, outcome)
        return result

    async def _fold_once(self, scope: MemoryScope, token_budget: int, *, first: bool) -> FoldResult | None:
        """One batch. None when a later batch finds nothing left to fold (no trace step for that)."""
        started = time.monotonic()
        row = await self._deps.memories.get(scope)
        from_version = row.version if row else None
        messages = await self._deps.messages.messages_after(
            scope.conversation_id, row.cursor if row else None, limit=self._config.max_fold_messages,
        )
        states = await self._deps.requests.states(
            list({item.request_id for item in messages if item.request_id is not None})
        )
        settled = _settled_prefix(list(messages), states)
        condensed = await self._condensed_for(scope, settled)
        plan = plan_fold(
            settled, row.notes_tokens if row and row.notes is not None else 0, token_budget,
            sizes={message_id: item.tokens for message_id, item in condensed.items()},
            # One compression takes whole turns until the whiteboard is under the target, leaving room
            # for the new notes (at most notes_max_tokens), so it ends under the target in one go.
            trigger=self._config.fold_trigger, target=self._config.fold_target,
            min_recent_turns=self._config.min_recent_turns, notes_reserve=self._config.notes_max_tokens,
        )
        batch = plan.batch
        if not batch and not first:
            return None
        turns = split_turns(batch)
        keep = must_keep(batch, row.notes if row else None)  # from the original text, condensed or not
        condensed.update(await self._condense_big_turns(scope, batch, token_budget, condensed))
        step_input = {
            "fromVersion": from_version,
            "totalTokens": plan.total_tokens,
            "triggerTokens": plan.trigger_tokens,
            "targetTokens": plan.target_tokens,
            "batchTokens": plan.batch_tokens,
            "foldMessages": len(batch),
            "firstMessageId": str(batch[0].id) if batch else None,
            "lastMessageId": str(batch[-1].id) if batch else None,
            "turnStatuses": [states.get(item.request_id, "UNKNOWN") for item in turns if item.request_id],
            "mustKeep": len(keep),
        }
        async with self._deps.tracer.step(
            scope.request_id, "MEMORY_UPDATE", self._config.model_role,
            prompt_version=self._deps.prompt_version, input=step_input,
        ) as step:
            if not batch:
                result = FoldResult(SKIPPED_NOTHING, from_version)
            else:
                result = await self._update(scope, row, batch, turns, states, keep, condensed)
            step.output = {
                "outcome": result.outcome,
                "toVersion": result.to_version,
                "reason": result.reason,
                "notes": clip(json.dumps(result.notes, ensure_ascii=False)) if result.notes is not None else None,
            }
            step.status = STEP_STATUS.get(result.outcome)
            step.error = result.reason if result.outcome in STEP_STATUS else None
        self._event("orch.memory.update", EVENT_OUTCOME[result.outcome], scope, {
            "outcome": result.outcome, "fromVersion": from_version, "toVersion": result.to_version,
            "foldMessages": len(batch), "totalTokens": plan.total_tokens, "batchTokens": plan.batch_tokens,
            "reason": result.reason,
        }, started)
        log.info("memory_update request_id=%s conversation_id=%s traceId=%s outcome=%s from=%s to=%s total=%d batch=%d",
                 scope.request_id, scope.conversation_id, scope.trace_id, result.outcome,
                 from_version, result.to_version, plan.total_tokens, plan.batch_tokens)
        return result

    async def _update(
        self, scope: MemoryScope, row: MemoryRow | None, batch: list[StoredMessage], turns: list, states: dict,
        keep: list[str], condensed: dict | None = None,
    ) -> FoldResult:
        old = row.notes if row else None
        from_version = row.version if row else None
        sources = [item.content for item in batch]
        action_results = any(item.role == "ACTION_RESULT" for item in batch)
        payload = {
            "currentNotes": old,
            "newTurns": [
                {
                    "requestStatus": states.get(turn.request_id, "UNKNOWN"),
                    "messages": [
                        {"role": item.role, "content": condensed[item.id].content if condensed and item.id in condensed
                         else item.content}
                        for item in turn.messages
                    ],
                }
                for turn in turns
            ],
            "mustKeep": keep,
            "limits": {
                "maxTokens": self._limits.max_tokens,
                "maxTopics": self._limits.max_topics,
                "maxRequirements": self._limits.max_requirements,
            },
        }
        messages = [
            ChatMessage("system", self._deps.prompt),
            ChatMessage("user", json.dumps(payload, ensure_ascii=False)),
        ]
        meta = self._meta(scope, PURPOSE_FOLD)

        def check(reply: ModelReply) -> dict[str, Any]:
            doc = normalize_doc(parse(reply.content))
            check_format(doc, self._validator, self._limits)
            check_content(old, doc, sources, action_results=action_results, keep=keep)
            return doc

        try:
            checked = await complete_checked(
                self._deps.models, self._config.model_role, messages, meta, check,
                repairs=self._config.repairs, feedback=lambda reason: FEEDBACK.format(reason=reason),
                json_output=True,
            )
        except Exception as exc:  # noqa: BLE001 - model unavailable after fallbacks, usage write failed, ...
            reason = describe(exc)
            await self._record_failure(scope, reason)
            return FoldResult(ERROR, from_version, reason=reason)
        if checked.value is None:
            reason = checked.rejection.reason if checked.rejection else "rejected"
            await self._record_failure(scope, reason)
            return FoldResult(REJECTED, from_version, reason=reason)

        notes = without_removals(checked.value)
        last = batch[-1]
        saved = await self._deps.memories.save(
            scope, notes, notes_tokens=notes_tokens(notes),
            cursor=Cursor(last.created_at, last.id), expected_version=from_version,
        )
        if not saved:
            return FoldResult(CONFLICT, from_version, reason="notes changed since they were read", notes=notes)
        return FoldResult(UPDATED, from_version, to_version=(from_version or 0) + 1, notes=checked.value)

    # ---------- standing requirements (memory spec 7.8) ----------

    async def _extract_requirements(self, scope: MemoryScope) -> None:
        """Pick up "from now on ..." requirements of this turn's user message right away; never raises."""
        prompt = self._deps.requirements_prompt
        if not self._config.extract_requirements or prompt is None:
            return
        try:
            rows = await self._deps.messages.recent_messages(scope.conversation_id, limit=50)
            message = next((m for m in rows if m.role == "USER" and m.request_id == scope.request_id), None)
            if message is None or not message.content.strip():
                return
            row = await self._deps.memories.get(scope)
            current = list((row.notes or {}).get("generalRequirements", [])) if row and row.notes else []
            async with self._deps.tracer.step(
                scope.request_id, "MEMORY_REQUIREMENTS", self._config.model_role,
                prompt_version="requirements", input={"current": len(current)},
            ) as step:
                checked = await extract(
                    self._deps.models, self._config.model_role, prompt, self._meta(scope, PURPOSE_REQUIREMENTS), message.content,
                    current, self._limits, repairs=self._config.repairs,
                )
                change = checked.value
                if change is None:
                    step.output = {"outcome": "REJECTED", "reason": checked.rejection.reason if checked.rejection else None}
                    return
                if change.empty:
                    step.output = {"outcome": "NONE"}
                    return
                notes = apply_change(row.notes if row else None, change)
                saved = await self._deps.memories.save_requirements(
                    scope, notes, notes_tokens=notes_tokens(notes),
                    expected_version=row.version if row else None,
                )
                step.output = {
                    "outcome": "UPDATED" if saved else CONFLICT,
                    "add": [{"text": text, "quote": quote} for text, quote in change.add],
                    "remove": [{"text": text, "reason": reason} for text, reason in change.remove],
                }
            log.info("memory_requirements request_id=%s conversation_id=%s add=%d remove=%d saved=%s",
                     scope.request_id, scope.conversation_id, len(change.add), len(change.remove), saved)
        except Exception:  # a missed requirement is picked up again when its turn is folded
            log.exception("memory_requirements failed request_id=%s conversation_id=%s",
                          scope.request_id, scope.conversation_id)

    # ---------- over-long turns (memory spec 7.7) ----------

    def _big_turn(self, token_budget: int) -> int:
        """Larger than the raw text a fold may leave: condensed before it is folded."""
        return int(token_budget * self._config.fold_target) - self._config.notes_max_tokens

    def _huge_turn(self, token_budget: int) -> int:
        """Larger than the whole whiteboard can hold: condensed even as the latest turn."""
        return self._hard_limit(token_budget) - self._config.notes_max_tokens

    async def _condensed_for(self, scope: MemoryScope, messages: list[StoredMessage]) -> dict:
        repo = self._deps.condensed
        if repo is None or not messages:
            return {}
        try:
            return await repo.get_many(scope, [item.id for item in messages])
        except Exception:  # without them the originals are used, never truncated
            log.exception("memory condensed versions unreadable conversation_id=%s", scope.conversation_id)
            return {}

    async def _condense_latest(self, scope: MemoryScope, token_budget: int) -> None:
        """The latest turn alone is past the whole whiteboard: condense its long messages now."""
        if self._deps.condensed is None or self._deps.condense_prompt is None:
            return
        try:
            row = await self._deps.memories.get(scope)
            messages = await self._deps.messages.messages_after(
                scope.conversation_id, row.cursor if row else None, limit=self._config.max_fold_messages,
            )
            spans = [span for span in turn_spans(messages) if span[3]]
            if not spans:
                return
            begin, finish, tokens, _ = spans[-1]
            if tokens <= self._huge_turn(token_budget):
                return
            await self._condense_messages(scope, list(messages[begin:finish]))
        except Exception:
            log.exception("memory_condense latest turn failed conversation_id=%s", scope.conversation_id)

    async def _condense_big_turns(
        self, scope: MemoryScope, batch: list[StoredMessage], token_budget: int, known: dict,
    ) -> dict:
        """Turns of this fold that are larger than a fold may leave raw: condense them before the fold reads them."""
        if self._deps.condensed is None or self._deps.condense_prompt is None:
            return {}
        found: dict = {}
        for begin, finish, tokens, _ in turn_spans(batch):
            if tokens > self._big_turn(token_budget):
                found.update(await self._condense_messages(scope, batch[begin:finish], known))
        return found

    async def _condense_messages(self, scope: MemoryScope, messages: list[StoredMessage], known: dict | None = None) -> dict:
        """Condense every message of a turn above segment_tokens that has no condensed version yet."""
        repo, prompt = self._deps.condensed, self._deps.condense_prompt
        assert repo is not None and prompt is not None
        known = known if known is not None else await self._condensed_for(scope, messages)
        made: dict = {}
        for item in messages:
            original = message_tokens(item)
            if item.id in known or original <= self._config.segment_tokens:
                continue
            async with self._deps.tracer.step(
                scope.request_id, "MEMORY_CONDENSE", self._config.model_role, prompt_version="condense",
                input={"messageId": str(item.id), "role": item.role, "tokens": original},
            ) as step:
                try:
                    result = await condense_text(
                        self._deps.models, self._config.model_role, prompt, self._meta(scope, PURPOSE_CONDENSE), item.content,
                        source_of(item.role), segment_tokens=self._config.segment_tokens,
                        overlap_tokens=self._config.segment_overlap_tokens,
                        summary_tokens=self._config.segment_summary_tokens,
                        parallel=self._config.condense_parallel, repairs=self._config.repairs,
                    )
                except CondenseFailed as failed:
                    step.output = {"outcome": "FAILED", "reason": str(failed)}
                    log.warning("memory_condense failed request_id=%s message_id=%s reason=%s",
                                scope.request_id, item.id, failed)
                    continue
                condensed = Condensed(result.content, result.tokens, result.segments)
                await repo.save(scope, item.id, condensed)
                made[item.id] = condensed
                step.output = {"outcome": "CONDENSED", "tokens": result.tokens, "segments": result.segments}
        return made

    def _meta(self, scope: MemoryScope, purpose: str) -> ModelCallMeta:
        """Platform cost: not billed, but every call is a usage_records row with its tokens and purpose."""
        return ModelCallMeta(
            scope.request_id, scope.user_id, scope.workspace_id, scope.project_id, billable=False, purpose=purpose,
        )

    async def _record_failure(self, scope: MemoryScope, reason: str) -> None:
        try:
            count = await self._deps.memories.record_failure(scope, reason)
        except Exception:
            log.exception("memory failure not recorded conversation_id=%s", scope.conversation_id)
            return
        if count >= self._config.failure_warn_after:
            log.warning("memory_update_failing request_id=%s conversation_id=%s traceId=%s failures=%d reason=%s",
                        scope.request_id, scope.conversation_id, scope.trace_id, count, reason)

    def _event(self, point: str, outcome: str, scope: MemoryScope, detail: dict, started: float) -> None:
        events = self._deps.integration_events
        if events is None:
            return
        events.record(
            point, outcome, trace_id=scope.trace_id, request_id=scope.request_id,
            workspace_id=scope.workspace_id, user_id=scope.user_id, detail=detail,
            latency_ms=int((time.monotonic() - started) * 1000),
        )


def _settled_prefix(batch: list[StoredMessage], states: dict) -> list[StoredMessage]:
    """Stop before the first turn whose request is still running: its answer is not written yet."""
    for index, item in enumerate(batch):
        if item.role == "USER" and item.request_id is not None:
            state = states.get(item.request_id)
            if state is not None and state not in TERMINAL:
                return batch[:index]
    return batch


def _cursor_json(cursor: Cursor | None) -> dict | None:
    if cursor is None:
        return None
    return {"createdAt": cursor.created_at.isoformat(), "messageId": str(cursor.message_id)}
