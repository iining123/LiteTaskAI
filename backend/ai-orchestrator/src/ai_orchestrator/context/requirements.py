"""Standing requirements, picked up right after each turn (memory spec 7.8).

The model decides whether the user's message states a requirement for the rest of the conversation; the
program only checks what it can check for sure: every quote is copied from the user's own message (plain
substring test after loose normalisation), removals name existing requirements with a reason, and the
limits hold. Nothing that fails these checks reaches the notes.
"""

import json
from dataclasses import dataclass
from typing import Any

from ai_orchestrator.context.notes import Limits, empty_notes, loose, normalize_text, strip_fence
from ai_orchestrator.model_gateway.checked import Checked, OutputRejected, complete_checked
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply

FEEDBACK = "Your output was rejected: {reason}. Return the corrected JSON object only."


@dataclass(frozen=True)
class RequirementsChange:
    add: list[tuple[str, str]]  # (text, quote)
    remove: list[tuple[str, str]]  # (existing text, reason)

    @property
    def empty(self) -> bool:
        return not self.add and not self.remove


def check_change(value: Any, user_message: str, current: list[str], limits: Limits) -> RequirementsChange:
    if not isinstance(value, dict) or not isinstance(value.get("add", []), list) \
            or not isinstance(value.get("remove", []), list):
        raise OutputRejected('the output must be {"add": [...], "remove": [...]}')
    said = loose(user_message)
    existing = {loose(text): text for text in current}
    problems: list[str] = []
    add: list[tuple[str, str]] = []
    remove: list[tuple[str, str]] = []
    for item in value.get("remove", []):
        text = item.get("text") if isinstance(item, dict) else None
        reason = item.get("reason") if isinstance(item, dict) else None
        if not isinstance(text, str) or loose(text) not in existing:
            problems.append(f'remove "{text}" is not one of currentRequirements')
        elif not isinstance(reason, str) or not reason.strip():
            problems.append(f'remove "{text}" needs a reason')
        elif all(loose(text) != loose(kept) for kept, _ in remove):  # naming one twice removes it once
            remove.append((existing[loose(text)], normalize_text(reason)))
    removed = {loose(text) for text, _ in remove}
    for item in value.get("add", []):
        text = item.get("text") if isinstance(item, dict) else None
        quote = item.get("quote") if isinstance(item, dict) else None
        if not isinstance(text, str) or not text.strip():
            problems.append("every added requirement needs a non-empty text")
        elif len(normalize_text(text)) > limits.max_requirement_chars:
            problems.append(f'requirement "{text}" is longer than {limits.max_requirement_chars} characters')
        elif not isinstance(quote, str) or not quote.strip() or loose(quote) not in said:
            problems.append(f'quote "{quote}" is not copied exactly from userMessage')
        elif loose(text) in existing and loose(text) not in removed:
            continue  # already there
        elif any(loose(text) == loose(kept) for kept, _ in add):
            continue  # listed twice in this change
        else:
            add.append((normalize_text(text), normalize_text(quote)))
    change = RequirementsChange(add, remove)
    # Count the list that apply_change will actually store, so the check and the write cannot disagree.
    if len(_apply(current, change)) > limits.max_requirements:
        problems.append(f"at most {limits.max_requirements} requirements are allowed")
    if problems:
        raise OutputRejected("; ".join(dict.fromkeys(problems)))
    return change


def _apply(current: list[str], change: RequirementsChange) -> list[str]:
    removed = {loose(text) for text, _ in change.remove}
    return [text for text in current if loose(text) not in removed] + [text for text, _ in change.add]


def apply_change(notes: dict[str, Any] | None, change: RequirementsChange) -> dict[str, Any]:
    """The notes with only generalRequirements changed."""
    doc = json.loads(json.dumps(notes)) if notes else empty_notes()
    doc["generalRequirements"] = _apply(doc.get("generalRequirements", []), change)
    return doc


async def extract(
    models: Any, role: str, prompt: str, meta: ModelCallMeta, user_message: str, current: list[str],
    limits: Limits, *, repairs: int,
) -> Checked[RequirementsChange]:
    """The checked change; value is None when the model's output never passed the checks."""
    payload = {
        "userMessage": user_message,
        "currentRequirements": current,
        "limits": {"maxRequirements": limits.max_requirements, "maxRequirementChars": limits.max_requirement_chars},
    }

    def check(reply: ModelReply) -> RequirementsChange:
        try:
            value = json.loads(strip_fence(reply.content or ""))
        except json.JSONDecodeError as error:
            raise OutputRejected("the output must be one JSON object") from error
        return check_change(value, user_message, current, limits)

    checked = await complete_checked(
        models, role,
        [ChatMessage("system", prompt), ChatMessage("user", json.dumps(payload, ensure_ascii=False))],
        meta, check, repairs=repairs, feedback=lambda reason: FEEDBACK.format(reason=reason), json_output=True,
    )
    return checked
