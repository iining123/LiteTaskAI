"""Over-long messages: split by structure, condense each section, join them back in order (memory spec 7.7).

split_segments is pure: it splits JSON by item first, and a hard cut (of text or of an item too big for one
section) backs off to whitespace and never falls inside an ID or a date. condense_text runs one checked model call per section, a few in parallel; every
section must keep the IDs and dates of its own text. Any section that still fails makes the whole message
fail: the caller keeps the original (never truncated) and tries again after a later turn.
"""

import asyncio
import json
import re
from dataclasses import dataclass
from typing import Any

from ai_orchestrator.context.notes import fact_spans, facts_in, missing_facts, strip_fence
from ai_orchestrator.core.tokens import estimate_tokens
from ai_orchestrator.model_gateway.checked import OutputRejected, complete_checked
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply

HEADER = "This message was too long; below are its {count} sections condensed in original order. The full text is stored."
BUSINESS_DATA = "BUSINESS_DATA"
USER_TEXT = "USER_TEXT"
FEEDBACK = "Your summary was rejected: {reason}. Return the corrected JSON object only."

_HEADING = re.compile(r"(?m)^(?=#{1,6}\s)")
_PARAGRAPH = re.compile(r"\n\s*\n")
_SENTENCE = re.compile(r"(?<=[.!?。！？；;])\s+")


@dataclass(frozen=True)
class Segment:
    text: str  # the section itself: what the summary must cover
    context: str  # the end of the previous section, for continuity only


@dataclass(frozen=True)
class CondenseResult:
    content: str
    tokens: int
    segments: int


class CondenseFailed(Exception):
    pass


def source_of(role: str) -> str:
    """User text exists only in the conversation; answers and action results come from project data."""
    return USER_TEXT if role == "USER" else BUSINESS_DATA


# ---------- splitting ----------


def _json_items(content: str) -> list[str] | None:
    """A JSON array (or an object holding one) as one string per item, the object's other fields first."""
    try:
        value = json.loads(content)
    except (ValueError, TypeError):
        return None
    if isinstance(value, list):
        return [json.dumps(item, ensure_ascii=False) for item in value]
    if isinstance(value, dict):
        lists = [key for key, item in value.items() if isinstance(item, list)]
        if not lists:
            return None
        key = max(lists, key=lambda name: len(value[name]))
        rest = {name: item for name, item in value.items() if name != key}
        head = [json.dumps(rest, ensure_ascii=False)] if rest else []
        return head + [json.dumps(item, ensure_ascii=False) for item in value[key]]
    return None


def _safe_cut(text: str, cut: int) -> int:
    """cut moved so it does not fall inside an ID or a date; text without spaces (Chinese) needs this."""
    for start, end in fact_spans(text):
        if start < cut < end:
            # Before the fact; a fact that alone fills the section (start 0) is kept whole after it instead.
            return start if start > 0 else end
    return cut


def _hard_split(text: str, size: int) -> list[str]:
    """Last resort: cut by size, backing off to the last whitespace, never inside an ID or a date."""
    parts: list[str] = []
    while estimate_tokens(text) > size:
        low, high = 1, len(text)
        while low < high:  # longest prefix within size
            middle = (low + high + 1) // 2
            if estimate_tokens(text[:middle]) <= size:
                low = middle
            else:
                high = middle - 1
        cut = low
        space = max(text.rfind(" ", 0, cut), text.rfind("\n", 0, cut))
        if space > cut // 2:
            cut = space + 1
        cut = _safe_cut(text, cut)
        parts.append(text[:cut])
        text = text[cut:]
    if text:
        parts.append(text)
    return parts


def _split_text(text: str, size: int, level: int = 0) -> list[str]:
    if estimate_tokens(text) <= size:
        return [text]
    splitters = [
        lambda t: [part for part in _HEADING.split(t) if part],
        lambda t: [part + "\n\n" for part in _PARAGRAPH.split(t)],
        lambda t: [line + "\n" for line in t.split("\n")],
        lambda t: _SENTENCE.split(t),
    ]
    if level >= len(splitters):
        return _hard_split(text, size)
    parts = splitters[level](text)
    if len(parts) <= 1:
        return _split_text(text, size, level + 1)
    pieces: list[str] = []
    for part in parts:
        pieces += _split_text(part, size, level + 1)
    return pieces


def _merge(pieces: list[str], size: int, joiner: str) -> list[str]:
    chunks: list[str] = []
    current: list[str] = []
    used = 0
    for piece in pieces:
        tokens = estimate_tokens(piece)
        if current and used + tokens > size:
            chunks.append(joiner.join(current))
            current, used = [], 0
        current.append(piece)
        used += tokens
    if current:
        chunks.append(joiner.join(current))
    return chunks


def _tail(text: str, tokens: int) -> str:
    if tokens <= 0:
        return ""
    start = len(text)
    while start > 0 and estimate_tokens(text[start - 1:]) <= tokens:
        start -= 1
    space = text.find(" ", start)
    return text[space + 1:] if 0 <= space < len(text) - 1 else text[start:]


def split_segments(content: str, size: int, overlap: int) -> list[Segment]:
    """Sections of about size tokens, cut along the content's own structure (memory spec 7.7)."""
    items = _json_items(content)
    if items is not None:
        pieces = [piece for item in items for piece in _hard_split(item, size)]
        chunks = _merge(pieces, size, "\n")
    else:
        chunks = _merge(_split_text(content, size), size, "")
    return [Segment(chunk, _tail(chunks[index - 1], overlap) if index else "") for index, chunk in enumerate(chunks)]


# ---------- condensing ----------


async def condense_text(
    models: Any,
    role: str,
    prompt: str,
    meta: ModelCallMeta,
    content: str,
    source: str,
    *,
    segment_tokens: int,
    overlap_tokens: int,
    summary_tokens: int,
    parallel: int,
    repairs: int,
) -> CondenseResult:
    """Condense content section by section. Raises CondenseFailed when any section cannot pass its checks."""
    segments = split_segments(content, segment_tokens, overlap_tokens)
    gate = asyncio.Semaphore(parallel)

    async def one(index: int, segment: Segment) -> str:
        keep = facts_in(segment.text)
        payload = {
            "source": source, "section": f"{index + 1}/{len(segments)}", "context": segment.context,
            "text": segment.text, "mustKeep": keep, "maxTokens": summary_tokens,
        }

        def check(reply: ModelReply) -> str:
            try:
                value = json.loads(strip_fence(reply.content or ""))
            except json.JSONDecodeError as error:
                raise OutputRejected("the output must be one JSON object with a summary string") from error
            summary = value.get("summary") if isinstance(value, dict) else None
            if not isinstance(summary, str) or not summary.strip():
                raise OutputRejected("summary must be a non-empty string")
            if estimate_tokens(summary) > summary_tokens:
                raise OutputRejected(f"summary is about {estimate_tokens(summary)} tokens; at most {summary_tokens}")
            missing = missing_facts(keep, summary)
            if missing:
                raise OutputRejected("summary is missing " + ", ".join(f'"{fact}"' for fact in missing[:10])
                                     + " from mustKeep")
            return " ".join(summary.split())

        async with gate:
            checked = await complete_checked(
                models, role,
                [ChatMessage("system", prompt), ChatMessage("user", json.dumps(payload, ensure_ascii=False))],
                meta, check, repairs=repairs, feedback=lambda reason: FEEDBACK.format(reason=reason),
                json_output=True,
            )
        if checked.value is None:
            reason = checked.rejection.reason if checked.rejection else "rejected"
            raise CondenseFailed(f"section {index + 1}/{len(segments)}: {reason}")
        return checked.value

    try:
        summaries = await asyncio.gather(*(one(index, segment) for index, segment in enumerate(segments)))
    except CondenseFailed:
        raise
    except Exception as error:  # model unavailable after fallbacks, usage write failed, ...
        raise CondenseFailed(str(error) or type(error).__name__) from error
    lines = [HEADER.format(count=len(segments))]
    lines += [f"[Section {index + 1}/{len(segments)}] {summary}" for index, summary in enumerate(summaries)]
    text = "\n".join(lines)
    # Last line of defence: each section kept its own facts, but a fact the split still broke belongs to
    # no section. Checking the whole message catches it; the caller then keeps the original.
    missing = missing_facts(facts_in(content), text)
    if missing:
        raise CondenseFailed("condensed text is missing " + ", ".join(f'"{fact}"' for fact in missing[:10]))
    return CondenseResult(text, estimate_tokens(text), len(segments))
