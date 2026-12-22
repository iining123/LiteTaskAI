import json
import re

from ai_orchestrator.context.base import MemoryContext
from ai_orchestrator.context.history import chat_history
from ai_orchestrator.model_gateway.checked import OutputRejected, complete_checked
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply


def match_mode(reply: str | None, mode_ids: list[str]) -> str | None:
    """Accept an exact mode ID, or one unambiguous mode ID wrapped in punctuation, quotes or casing."""
    candidate = (reply or "").strip()
    if candidate in mode_ids:
        return candidate
    words = set(re.sub(r"[^A-Z0-9_]+", " ", candidate.upper()).split())
    found = [mode for mode in mode_ids if mode.upper() in words]
    return found[0] if len(found) == 1 else None


class IntentClassifier:
    def __init__(self, model_gateway: ModelGateway, prompt: str, mode_ids: list[str]) -> None:
        self._models = model_gateway
        self._prompt = prompt
        self._mode_ids = mode_ids

    async def classify(self, message: str, memory: MemoryContext, meta: ModelCallMeta) -> str:

        def check(reply: ModelReply) -> str:
            mode = match_mode(reply.content, self._mode_ids)
            if mode is None:
                raise OutputRejected("reply is not one of the allowed modes")
            return mode

        checked = await complete_checked(
            self._models,
            "planner",
            [
                ChatMessage("system", self._prompt + "\nAllowed modes: " + json.dumps(self._mode_ids)),
                *chat_history(memory),
                ChatMessage("user", message),
            ],
            meta,
            check,
            repairs=0,
        )
        # An unrecognised intent falls back to the general CHAT mode.
        return checked.value if checked.value is not None else "CHAT"
