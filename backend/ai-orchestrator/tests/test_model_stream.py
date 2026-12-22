import asyncio
import sys
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.core.config_models import ModelRoleConfig, ModelsConfig
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.gateway import ModelGateway
from ai_orchestrator.model_gateway.types import ChatMessage, ModelCallMeta


class FakeStream:
    def __init__(self, items):
        self.items = iter(items)
        self.aclose = AsyncMock()

    def __aiter__(self):
        return self

    async def __anext__(self):
        try:
            item = next(self.items)
        except StopIteration:
            raise StopAsyncIteration from None
        if isinstance(item, BaseException):
            raise item
        return item


def text(value, **delta):
    return {"choices": [{"delta": {"content": value, **delta}}]}


def usage(**fields):
    return {"choices": [], "usage": fields}


@pytest.fixture
def harness(monkeypatch):
    provider = SimpleNamespace(acompletion=AsyncMock())
    monkeypatch.setitem(sys.modules, "litellm", provider)
    recorder = SimpleNamespace(record_model_call=AsyncMock())
    config = ModelsConfig(roles={"summarizer": ModelRoleConfig(
        primary="fake/primary", fallbacks=["fake/backup"], max_output_tokens=200, temperature=0.4,
    )})
    meta = ModelCallMeta(
        request_id=uuid4(), user_id=uuid4(), workspace_id=uuid4(), project_id=uuid4(),
    )
    messages = [ChatMessage(role="system", content="Summarize"), ChatMessage(role="user", content="Hi")]
    return SimpleNamespace(
        provider=provider, recorder=recorder, config=config, meta=meta, messages=messages,
        gateway=ModelGateway(config, recorder),
    )


async def collect(harness):
    return [delta async for delta in harness.gateway.stream("summarizer", harness.messages, harness.meta)]


async def test_yields_text_incrementally_then_records_usage(harness):
    h = harness
    response = FakeStream([
        text(None, role="assistant"), text("Hello"), text(" "), text("world"),
        usage(prompt_tokens=10, completion_tokens=8, prompt_cache_hit_tokens=4,
              prompt_cache_miss_tokens=6, completion_tokens_details={"reasoning_tokens": 3}),
    ])
    h.provider.acompletion.return_value = response
    stream = h.gateway.stream("summarizer", h.messages, h.meta)
    assert await anext(stream) == "Hello"
    h.recorder.record_model_call.assert_not_awaited()
    assert await anext(stream) == " "
    assert await anext(stream) == "world"
    with pytest.raises(StopAsyncIteration):
        await anext(stream)
    h.provider.acompletion.assert_awaited_once_with(
        model="fake/primary", messages=[message.to_litellm() for message in h.messages],
        stream=True, stream_options={"include_usage": True}, max_tokens=200, temperature=0.4,
    )
    h.recorder.record_model_call.assert_awaited_once()
    record = h.recorder.record_model_call.await_args
    assert record.args == (h.meta,)
    assert record.kwargs["model"] == "fake/primary"
    assert record.kwargs["status"] == "SUCCEEDED" and record.kwargs["error_code"] is None
    assert record.kwargs["tokens"] == TokenUsage(input_cache_hit=4, input_cache_miss=6, output=5, reasoning=3)
    assert record.kwargs["latency_ms"] >= 0
    response.aclose.assert_awaited_once()


async def test_supports_object_chunks_and_openai_usage(harness):
    h = harness
    response = FakeStream([
        SimpleNamespace(choices=[SimpleNamespace(delta=SimpleNamespace(content="Answer"))], usage=None),
        SimpleNamespace(choices=[], usage=SimpleNamespace(
            prompt_tokens=20, completion_tokens=7, prompt_tokens_details={"cached_tokens": 5},
            completion_tokens_details={"reasoning_tokens": 2},
        )),
    ])
    h.provider.acompletion.return_value = response
    assert await collect(h) == ["Answer"]
    assert h.recorder.record_model_call.await_args.kwargs["tokens"] == TokenUsage(
        input_cache_hit=5, input_cache_miss=15, output=5, reasoning=2,
    )


async def test_cumulative_usage_is_not_double_counted(harness):
    h = harness
    h.provider.acompletion.return_value = FakeStream([
        usage(prompt_tokens=10, completion_tokens=1), text("A"),
        usage(prompt_tokens=10, completion_tokens=4), {"usage": None, "choices": []},
    ])
    assert await collect(h) == ["A"]
    assert h.recorder.record_model_call.await_args.kwargs["tokens"].total == 14


async def test_ignores_reasoning_and_tool_fragments(harness):
    h = harness
    h.provider.acompletion.return_value = FakeStream([
        text(None, reasoning_content="Private reasoning"),
        text("", tool_calls=[{"id": "call-1"}]),
        {"choices": [{"delta": None}]}, text("Visible answer"), usage(prompt_tokens=1, completion_tokens=2),
    ])
    assert await collect(h) == ["Visible answer"]


@pytest.mark.parametrize("during_iteration", [False, True])
async def test_fallback_before_any_text_records_both_attempts(harness, during_iteration):
    h = harness
    failure = ConnectionError("Primary unavailable")
    primary = FakeStream([text(None), failure]) if during_iteration else failure
    backup = FakeStream([text("Backup"), usage(prompt_tokens=3, completion_tokens=2)])
    h.provider.acompletion.side_effect = [primary, backup]
    assert await collect(h) == ["Backup"]
    assert [call.kwargs["model"] for call in h.provider.acompletion.await_args_list] == [
        "fake/primary", "fake/backup",
    ]
    records = h.recorder.record_model_call.await_args_list
    assert [(record.kwargs["model"], record.kwargs["status"]) for record in records] == [
        ("fake/primary", "FAILED"), ("fake/backup", "SUCCEEDED"),
    ]
    assert records[0].kwargs["error_code"] == "ConnectionError"
    if during_iteration:
        primary.aclose.assert_awaited_once()
    backup.aclose.assert_awaited_once()


async def test_midstream_failure_never_appends_a_backup_answer(harness):
    h = harness
    response = FakeStream([
        usage(prompt_tokens=3, completion_tokens=1), text("Partial answer"), ConnectionError("Disconnected"),
    ])
    h.provider.acompletion.return_value = response
    stream = h.gateway.stream("summarizer", h.messages, h.meta)
    assert await anext(stream) == "Partial answer"
    with pytest.raises(AiError) as caught:
        await anext(stream)
    assert caught.value.code == ErrorCode.UPSTREAM_UNAVAILABLE
    assert isinstance(caught.value.__cause__, ConnectionError)
    h.provider.acompletion.assert_awaited_once()
    record = h.recorder.record_model_call.await_args.kwargs
    assert record["status"] == "FAILED" and record["tokens"].total == 4
    response.aclose.assert_awaited_once()


async def test_all_models_failing_raises_standard_upstream_error(harness):
    h = harness
    h.provider.acompletion.side_effect = [ConnectionError("Primary"), TimeoutError("Backup")]
    with pytest.raises(AiError) as caught:
        await collect(h)
    assert caught.value.code == ErrorCode.UPSTREAM_UNAVAILABLE
    assert isinstance(caught.value.__cause__, TimeoutError)
    assert h.recorder.record_model_call.await_count == 2
    assert all(call.kwargs["status"] == "FAILED" for call in h.recorder.record_model_call.await_args_list)


async def test_missing_usage_is_not_reported_as_successful_zero_usage(harness):
    h = harness
    h.provider.acompletion.return_value = FakeStream([text("Answer without usage")])
    with pytest.raises(AiError):
        await collect(h)
    h.provider.acompletion.assert_awaited_once()
    record = h.recorder.record_model_call.await_args.kwargs
    assert record["status"] == "FAILED" and record["error_code"] == "_MissingStreamUsage"


async def test_empty_answer_with_usage_is_a_successful_call(harness):
    h = harness
    h.provider.acompletion.return_value = FakeStream([usage(prompt_tokens=2, completion_tokens=0)])
    assert await collect(h) == []
    assert h.recorder.record_model_call.await_args.kwargs["status"] == "SUCCEEDED"


async def test_explicit_stream_close_records_failure_and_releases_provider(harness):
    h = harness
    response = FakeStream([text("First"), text("Second")])
    h.provider.acompletion.return_value = response
    stream = h.gateway.stream("summarizer", h.messages, h.meta)
    assert await anext(stream) == "First"
    await stream.aclose()
    response.aclose.assert_awaited_once()
    h.recorder.record_model_call.assert_awaited_once()
    record = h.recorder.record_model_call.await_args.kwargs
    assert record["status"] == "FAILED" and record["error_code"] == "GeneratorExit"
    h.provider.acompletion.assert_awaited_once()


async def test_cancellation_is_propagated_and_recorded(harness):
    h = harness
    entered = asyncio.Event()

    class BlockedStream(FakeStream):
        async def __anext__(self):
            entered.set()
            await asyncio.Event().wait()

    response = BlockedStream([])
    h.provider.acompletion.return_value = response
    consumer = asyncio.create_task(collect(h))
    await entered.wait()
    consumer.cancel()
    with pytest.raises(asyncio.CancelledError):
        await consumer
    response.aclose.assert_awaited_once()
    h.recorder.record_model_call.assert_awaited_once()
    record = h.recorder.record_model_call.await_args.kwargs
    assert record["status"] == "FAILED" and record["error_code"] == "CancelledError"
    h.provider.acompletion.assert_awaited_once()


async def test_cancelled_connection_attempt_still_records_usage(harness):
    h = harness
    h.provider.acompletion.side_effect = asyncio.CancelledError()
    with pytest.raises(asyncio.CancelledError):
        await collect(h)
    h.provider.acompletion.assert_awaited_once()
    h.recorder.record_model_call.assert_awaited_once()
    assert h.recorder.record_model_call.await_args.kwargs["error_code"] == "CancelledError"


async def test_recorder_failure_is_not_retried_as_a_model_failure(harness):
    h = harness
    response = FakeStream([text("Answer"), usage(prompt_tokens=1, completion_tokens=1)])
    h.provider.acompletion.return_value = response
    h.recorder.record_model_call.side_effect = RuntimeError("Database unavailable")
    with pytest.raises(RuntimeError, match="Database unavailable"):
        await collect(h)
    h.provider.acompletion.assert_awaited_once()
    h.recorder.record_model_call.assert_awaited_once()
    response.aclose.assert_awaited_once()


async def test_cleanup_failure_does_not_hide_original_provider_error(harness):
    h = harness
    response = FakeStream([text("Partial"), ConnectionError("Original failure")])
    response.aclose.side_effect = RuntimeError("Cleanup failure")
    h.provider.acompletion.return_value = response
    with pytest.raises(AiError) as caught:
        await collect(h)
    assert isinstance(caught.value.__cause__, ConnectionError)
    assert h.recorder.record_model_call.await_args.kwargs["error_code"] == "ConnectionError"


async def test_unknown_role_is_rejected_without_calling_provider(harness):
    h = harness
    with pytest.raises(KeyError):
        async for _ in h.gateway.stream("unknown", h.messages, h.meta):
            pass
    h.provider.acompletion.assert_not_awaited()
    h.recorder.record_model_call.assert_not_awaited()
