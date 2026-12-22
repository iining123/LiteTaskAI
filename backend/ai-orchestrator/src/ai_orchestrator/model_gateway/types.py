"""OpenAI-compatible messages exchanged between agents, the planner, synthesis, and Model Gateway."""

from dataclasses import dataclass, field
from typing import Any, Literal
from uuid import UUID

from ai_orchestrator.contracts.common import TokenUsage


@dataclass(frozen=True)
class ToolCallRequest:
    """A tool call requested by the model, with arguments parsed from JSON into a dictionary.

    When the model's arguments are not a JSON object, arguments is empty and argument_error says why,
    so the agent can hand the problem back to the model instead of failing the request.
    """

    id: str
    name: str
    arguments: dict[str, Any]
    argument_error: str | None = None


@dataclass(frozen=True)
class ChatMessage:
    role: Literal["system", "user", "assistant", "tool"]
    content: str | None = None
    tool_calls: list[ToolCallRequest] = field(default_factory=list)  # Assistant messages only.
    tool_call_id: str | None = None  # Tool messages only: identifies the corresponding tool call.

    def to_litellm(self) -> dict[str, Any]:
        """Convert this message into a LiteLLM / OpenAI message dictionary."""
        import json

        message: dict[str, Any] = {"role": self.role, "content": self.content}
        if self.role == "assistant" and self.tool_calls:
            message["tool_calls"] = [
                {
                    "id": call.id,
                    "type": "function",
                    "function": {
                        "name": call.name,
                        "arguments": json.dumps(call.arguments, ensure_ascii=False),
                    },
                }
                for call in self.tool_calls
            ]
        if self.role == "tool":
            message["tool_call_id"] = self.tool_call_id
        return message


@dataclass(frozen=True)
class ToolSpec:
    """A tool definition for model function calling; parameters is a JSON Schema."""

    name: str
    description: str
    parameters: dict[str, Any]


@dataclass(frozen=True)
class ModelCallMeta:
    """Attribution for usage_records; agent fields are None for intent, planning, and synthesis calls."""

    request_id: UUID
    user_id: UUID
    workspace_id: UUID
    project_id: UUID
    agent_id: str | None = None
    agent_run_id: UUID | None = None
    # False: a platform cost (the background memory update); kept out of user stats and the billing event
    billable: bool = True
    # What a platform-cost call was for, kept in usage_records.dimensions (e.g. MEMORY_FOLD); None for user calls
    purpose: str | None = None


@dataclass(frozen=True)
class ModelReply:
    model: str
    content: str | None
    tool_calls: list[ToolCallRequest] = field(default_factory=list)
    usage: TokenUsage = field(default_factory=TokenUsage)
    trace_step_id: int | None = None  # the MODEL_CALL trace step, so a check can mark the output rejected
