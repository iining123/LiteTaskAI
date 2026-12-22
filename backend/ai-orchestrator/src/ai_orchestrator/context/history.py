"""Reading conversation messages for the context strategies; truncate and summary share these rules.

The filter rules are the ones the orchestrator's _load_history used before the memory system:
stop at the current request's own message, skip anything written after the request started,
keep only USER / ASSISTANT / ACTION_RESULT, and prefix action results so the model can tell them
apart from its own answers.
"""

from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from itertools import pairwise
from typing import TYPE_CHECKING
from uuid import UUID

from ai_orchestrator.context.base import HistoryMessage, MemoryContext, MemoryScope
from ai_orchestrator.core.tokens import estimate_tokens
from ai_orchestrator.persistence.models import Message

if TYPE_CHECKING:
    from ai_orchestrator.model_gateway.types import ChatMessage
    from ai_orchestrator.persistence.repositories.condensed import Condensed

HISTORY_ROLES = ("USER", "ASSISTANT", "ACTION_RESULT")
ACTION_RESULT_PREFIX = "[Action result]\n"


# Rows of persistence.models.Message; tests pass look-alike objects with the same fields.
StoredMessage = Message


def visible_before(messages: Iterable[StoredMessage], scope: MemoryScope) -> list[StoredMessage]:
    """Messages (chronological) that the current request may see as history."""
    kept: list[StoredMessage] = []
    for item in messages:
        if item.request_id == scope.request_id:
            break
        if item.created_at > scope.started_at:
            continue
        if item.role in HISTORY_ROLES:
            kept.append(item)
    return kept


def to_history(item: StoredMessage, condensed: "Condensed | None" = None) -> HistoryMessage:
    """One stored message as history; a message with a condensed version (memory spec 7.7) shows that instead."""
    content = condensed.content if condensed is not None else item.content
    if item.role == "ACTION_RESULT":
        content = ACTION_RESULT_PREFIX + content
    tokens = estimate_tokens(content) if condensed is not None else max(item.tokens or 0, estimate_tokens(content))
    return HistoryMessage("user" if item.role == "USER" else "assistant", content, tokens)


def fit_newest(history: Sequence[HistoryMessage], token_budget: int) -> list[HistoryMessage]:
    """Keep the newest messages that fit, dropping from the oldest; stops at the first one that does not fit."""
    kept: list[HistoryMessage] = []
    used = 0
    for message in reversed(history):
        if used + message.tokens > token_budget:
            break
        kept.append(message)
        used += message.tokens
    kept.reverse()
    return kept


# ---------- turns, for folding old messages into the notes ----------


@dataclass
class Turn:
    """One user question and what followed it, grouped by request_id.

    A supplement is a message whose turn's USER message was folded earlier (a late action
    result): it has no USER message of its own in the batch.
    """

    request_id: UUID | None
    messages: list[StoredMessage] = field(default_factory=list)
    supplement: bool = False


def split_turns(messages: Sequence[StoredMessage]) -> list[Turn]:
    """Group chronological messages into turns: each USER message opens one; replies join by request_id."""
    turns: list[Turn] = []
    by_request: dict[UUID, Turn] = {}
    for item in messages:
        if item.role not in HISTORY_ROLES:
            continue
        if item.role == "USER":
            turn = Turn(item.request_id, [item])
            turns.append(turn)
            if item.request_id is not None:
                by_request[item.request_id] = turn
            continue
        owner = by_request.get(item.request_id) if item.request_id is not None else None
        if owner is not None:
            owner.messages.append(item)
        else:
            supplement = Turn(item.request_id, [item], supplement=True)
            turns.append(supplement)
            if item.request_id is not None:
                by_request[item.request_id] = supplement
    return turns


@dataclass(frozen=True)
class FoldPlan:
    """What plan_fold decided, with the numbers the trace records (memory spec 7.1)."""

    batch: list[StoredMessage]
    total_tokens: int  # notes + every message considered, before folding
    trigger_tokens: int
    target_tokens: int
    batch_tokens: int


Sizes = Mapping[UUID, int]  # message id -> tokens, for messages that have a condensed version


def message_tokens(item: StoredMessage, sizes: Sizes | None = None) -> int:
    """The same measure build uses (to_history), so "does it fit" and "is it over the line" agree."""
    if item.role not in HISTORY_ROLES:
        return 0
    if sizes and item.id in sizes:
        return sizes[item.id]
    return to_history(item).tokens


def _segments(messages: Sequence[StoredMessage], sizes: Sizes | None = None) -> list[tuple[int, int, int, bool]]:
    """(start, end, tokens, opens_with_user) per turn: each USER message opens one; leading replies form their own."""
    starts = [index for index, item in enumerate(messages) if item.role == "USER"]
    if not starts or starts[0] != 0:
        starts = [0, *starts]
    bounds = [*starts, len(messages)]
    return [
        (begin, finish, sum(message_tokens(item, sizes) for item in messages[begin:finish]),
         messages[begin].role == "USER")
        for begin, finish in pairwise(bounds)
        if finish > begin
    ]


def turn_spans(messages: Sequence[StoredMessage], sizes: Sizes | None = None) -> list[tuple[int, int, int, bool]]:
    """Public view of the turn segmentation used by plan_fold, for the oversized-turn checks (memory spec 7.7)."""
    return _segments(messages, sizes)


def plan_fold(
    messages: Sequence[StoredMessage],
    notes_tokens: int,
    token_budget: int,
    *,
    trigger: float,
    target: float,
    min_recent_turns: int,
    notes_reserve: int,
    sizes: Sizes | None = None,
) -> FoldPlan:
    """What one compression folds: the shortest prefix of whole turns that brings the whiteboard under target.

    Nothing while notes + messages stay at or under trigger x budget. Otherwise whole turns are taken
    from the oldest until the raw messages left are at most target x budget - notes_reserve, so that
    with the new notes (at most notes_reserve tokens, checked when they are written) the whiteboard ends
    at or under the target in one go. A turn is never split: if the first turn alone does not get there,
    the next whole turn is taken too. The last min_recent_turns turns never fold.
    """
    segments = _segments(messages, sizes)
    raw = sum(tokens for _, _, tokens, _ in segments)
    total = notes_tokens + raw
    trigger_tokens, target_tokens = int(token_budget * trigger), int(token_budget * target)
    plan = FoldPlan([], total, trigger_tokens, target_tokens, 0)
    if total <= trigger_tokens:
        return plan
    turns_with_user = [index for index, segment in enumerate(segments) if segment[3]]
    if len(turns_with_user) <= min_recent_turns:
        return plan
    protected_from = turns_with_user[len(turns_with_user) - min_recent_turns]
    goal = max(0, target_tokens - notes_reserve)
    end, batch_tokens = 0, 0
    for _, finish, tokens, _ in segments[:protected_from]:
        end, batch_tokens, raw = finish, batch_tokens + tokens, raw - tokens
        if raw <= goal:
            break
    return FoldPlan(list(messages[:end]), total, trigger_tokens, target_tokens, batch_tokens)


# ---------- the whiteboard's hard limit (memory spec 6) ----------

def history_turns(history: Sequence[HistoryMessage]) -> list[list[HistoryMessage]]:
    """Group history into turns: each user message opens one; leading assistant messages form their own."""
    turns: list[list[HistoryMessage]] = []
    for item in history:
        if item.role == "user" or not turns:
            turns.append([item])
        else:
            turns[-1].append(item)
    return turns


def fit_whiteboard(
    history: Sequence[HistoryMessage], limit: int, min_recent_turns: int,
) -> tuple[list[HistoryMessage], int]:
    """Everything fits under the hard limit: keep it all, the latest turns complete even past the budget.

    Over the limit: leave out whole turns from the oldest, never the last min_recent_turns. No message is
    ever cut: an over-long latest turn is handled by its condensed version (memory spec 7.7), and without one
    it goes in whole. Returns the kept messages and how many were left out; those stay in the database and
    after the cursor, so a later fold brings them back through the notes.
    """
    turns = history_turns(history)
    total = sum(item.tokens for turn in turns for item in turn)
    dropped = 0
    while total > limit and len(turns) > min_recent_turns:
        oldest = turns.pop(0)
        total -= sum(item.tokens for item in oldest)
        dropped += len(oldest)
    return [item for turn in turns for item in turn], dropped


def chat_history(memory: MemoryContext) -> list["ChatMessage"]:
    """What intent and synthesis put before the current message: the notes (if any), then the recent turns."""
    from ai_orchestrator.model_gateway.types import ChatMessage

    messages = [ChatMessage("system", memory.notes)] if memory.notes else []
    return messages + [ChatMessage(item.role, item.content) for item in memory.recent]
