import json

import pytest

from ai_orchestrator.model_gateway.types import ChatMessage, ToolCallRequest


@pytest.mark.parametrize("role", ["system", "user", "assistant"])
def test_text_message_contains_only_role_and_content(role):
    assert ChatMessage(role=role, content="Hello").to_litellm() == {
        "role": role, "content": "Hello",
    }


def test_tool_calls_preserve_ids_and_serialize_arguments():
    arguments = {"title": "New task", "options": {"enabled": True}, "members": ["u1"]}
    calls = [
        ToolCallRequest(id="call-1", name="create_task", arguments=arguments),
        ToolCallRequest(id="call-2", name="list_tasks", arguments={}),
    ]
    result = ChatMessage(role="assistant", tool_calls=calls).to_litellm()
    assert result["content"] is None
    assert result["role"] == "assistant"
    for original, converted in zip(calls, result["tool_calls"], strict=True):
        assert converted["id"] == original.id
        assert converted["type"] == "function"
        assert converted["function"]["name"] == original.name
        assert isinstance(converted["function"]["arguments"], str)
        assert json.loads(converted["function"]["arguments"]) == original.arguments
    assert calls[0].arguments == arguments


def test_tool_result_links_to_original_call():
    assert ChatMessage(role="tool", content='{"ok": true}', tool_call_id="call-1").to_litellm() == {
        "role": "tool", "content": '{"ok": true}', "tool_call_id": "call-1",
    }


def test_assistant_can_include_text_alongside_tool_calls():
    result = ChatMessage(
        role="assistant", content="Query tasks", tool_calls=[ToolCallRequest("call-1", "list_tasks", {})],
    ).to_litellm()
    assert result["content"] == "Query tasks"
    assert result["tool_calls"][0]["id"] == "call-1"
