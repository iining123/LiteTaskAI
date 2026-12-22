"""Call a model role and check its output: one shared flow, with the standard supplied by the caller.

The flow is the same everywhere: call the model, run the caller's check, and when the output is
rejected, send the reason back for a repair until the repair allowance is used up. What counts as
valid (check) and what to do when every attempt is rejected stay with the caller, because those
differ per call site: intent falls back to CHAT, the planner fails the request, an agent reports
PARTIAL.
"""

import json
import logging
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

from jsonschema import Draft202012Validator
from jsonschema.exceptions import ValidationError

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply, ToolSpec

if TYPE_CHECKING:
    from ai_orchestrator.model_gateway.gateway import ModelGateway

log = logging.getLogger(__name__)


class OutputRejected(Exception):
    """Raised by a check: reason goes back to the model and into the log."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


@dataclass
class Checked[T]:
    """value is set when an attempt passed; otherwise rejection is the last one raised by the check."""

    value: T | None
    rejection: OutputRejected | None
    attempts: int
    usage: TokenUsage = field(default_factory=TokenUsage)


def default_feedback(reason: str) -> str:
    return f"Your output is invalid: {reason}. Return a corrected output only."


async def complete_checked[T](
    models: "ModelGateway",
    role: str,
    messages: list[ChatMessage],
    meta: ModelCallMeta,
    check: Callable[[ModelReply], T],
    *,
    repairs: int,
    feedback: Callable[[str], str] = default_feedback,
    tools: list[ToolSpec] | None = None,
    json_output: bool = False,
) -> Checked[T]:
    """Run up to 1 + repairs attempts. messages is not modified; repair turns are appended to a copy."""
    conversation = list(messages)
    usage = TokenUsage()
    rejection = OutputRejected("no attempt was made")
    for attempt in range(1, repairs + 2):
        if json_output:
            reply = await models.complete(role, conversation, meta, tools=tools, json_output=True)
        else:
            reply = await models.complete(role, conversation, meta, tools=tools)
        usage = usage + reply.usage
        try:
            return Checked(check(reply), None, attempt, usage)
        except OutputRejected as rejected:
            rejection = rejected
            await models.reject(reply, rejected.reason)
            log.warning(
                "Model output rejected role=%s request_id=%s agent_id=%s attempt=%d reason=%s reply=%.2000r",
                role, meta.request_id, meta.agent_id, attempt, rejected.reason, reply.content,
            )
        conversation += [
            ChatMessage("assistant", reply.content or ""), ChatMessage("user", feedback(rejection.reason)),
        ]
    return Checked(None, rejection, repairs + 1, usage)


def json_schema_check(validator: Draft202012Validator) -> Callable[[ModelReply], Any]:
    """Standard check for agent outputs: a JSON document that matches the agent's output schema."""

    def check(reply: ModelReply) -> Any:
        try:
            output = json.loads(reply.content or "")
            validator.validate(output)
        except json.JSONDecodeError as error:
            raise OutputRejected(error.msg) from error
        except ValidationError as error:
            raise OutputRejected(error.message) from error
        return output

    return check
