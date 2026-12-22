"""complete_checked: the shared call-check-repair flow used by intent, planner and agents."""

from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest
from jsonschema import Draft202012Validator

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.model_gateway.checked import OutputRejected, complete_checked, json_schema_check
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta, ModelReply


def meta():
    return ModelCallMeta(uuid4(), uuid4(), uuid4(), uuid4())


def reply(content, output_tokens=1):
    return ModelReply("fake", content, usage=TokenUsage(output=output_tokens))


def digits(r: ModelReply) -> int:
    if not (r.content or "").isdigit():
        raise OutputRejected(f"{r.content!r} is not a number")
    return int(r.content or "")


async def test_valid_first_reply_needs_no_repair():
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=reply("42", 3)))
    checked = await complete_checked(models, "planner", [ChatMessage("user", "q")], meta(), digits, repairs=1)
    assert (checked.value, checked.rejection, checked.attempts) == (42, None, 1)
    assert checked.usage == TokenUsage(output=3)


async def test_rejection_is_sent_back_and_usage_covers_every_attempt():
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(side_effect=[reply("forty", 2), reply("40", 5)]))
    original = [ChatMessage("user", "q")]
    checked = await complete_checked(
        models, "planner", original, meta(), digits, repairs=1, feedback=lambda reason: f"Fix: {reason}",
    )
    assert (checked.value, checked.attempts) == (40, 2)
    assert checked.usage == TokenUsage(output=7)
    repair_turn = models.complete.call_args_list[1].args[1]
    assert [(m.role, m.content) for m in repair_turn[-2:]] == [
        ("assistant", "forty"), ("user", "Fix: 'forty' is not a number"),
    ]
    assert original == [ChatMessage("user", "q")]


async def test_exhausted_repairs_return_the_last_rejection_and_log_it(caplog):
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(side_effect=[reply("a"), reply("b")]))
    checked = await complete_checked(models, "agent", [ChatMessage("user", "q")], meta(), digits, repairs=1)
    assert checked.value is None
    assert checked.rejection is not None and checked.rejection.reason == "'b' is not a number"
    assert models.complete.await_count == 2
    assert "'a' is not a number" in caplog.text and "'b' is not a number" in caplog.text


@pytest.mark.parametrize("json_output", [False, True])
async def test_model_options_are_passed_through(json_output):
    models = SimpleNamespace(reject=AsyncMock(), complete=AsyncMock(return_value=reply("1")))
    await complete_checked(models, "planner", [], meta(), digits, repairs=0, json_output=json_output)
    kwargs = models.complete.await_args.kwargs
    assert kwargs["tools"] is None
    assert kwargs.get("json_output", False) is json_output


@pytest.mark.parametrize("content,reason", [
    ("not json", "Expecting value"),
    ('{"summary": 1}', "is not of type 'string'"),
])
def test_json_schema_check_explains_the_problem(content, reason):
    validator = Draft202012Validator({"type": "object", "properties": {"summary": {"type": "string"}}})
    with pytest.raises(OutputRejected, match=reason):
        json_schema_check(validator)(reply(content))
    assert json_schema_check(validator)(reply('{"summary": "ok"}')) == {"summary": "ok"}
