"""Call configured model roles and record usage for each provider attempt.

Streaming calls request usage explicitly. Fallbacks are allowed only before
any text has been emitted, so different answers are never joined together.
Each call is one MODEL_CALL trace step holding the output; the input is not
stored, since it is rebuilt from the steps before it.
"""

import asyncio
import json
import time
from collections.abc import AsyncGenerator, AsyncIterator, Mapping
from contextlib import aclosing
from typing import Any

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.core.config_models import ModelsConfig
from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.model_gateway.types import (
    ChatMessage,
    ModelCallMeta,
    ModelReply,
    ToolCallRequest,
    ToolSpec,
)
from ai_orchestrator.model_gateway.usage import normalize_usage
from ai_orchestrator.tracing.tracer import Step, Tracer, clip
from ai_orchestrator.usage.recorder import UsageRecorder


class _MissingStreamUsage(RuntimeError):
    """The provider ended a stream without the requested usage data."""


def _field(value: Any, name: str) -> Any:
    """Read both dictionary chunks and LiteLLM response objects."""
    return value.get(name) if isinstance(value, Mapping) else getattr(value, name, None)


def parse_tool_call(call: Any) -> ToolCallRequest:
    """Malformed arguments become argument_error instead of an exception that would fail the request."""
    name = call.function.name
    try:
        arguments = json.loads(call.function.arguments or "{}")
    except ValueError as exc:
        return ToolCallRequest(call.id, name, {}, f"arguments are not valid JSON ({exc})")
    if not isinstance(arguments, dict):
        return ToolCallRequest(call.id, name, {}, "arguments must be a JSON object")
    return ToolCallRequest(call.id, name, arguments)


def _reply_output(reply: ModelReply) -> dict[str, Any]:
    output: dict[str, Any] = {"content": clip(reply.content)}
    if reply.tool_calls:
        output["toolCalls"] = [
            {"id": call.id, "name": call.name, "arguments": call.arguments, "argumentError": call.argument_error}
            for call in reply.tool_calls
        ]
    return output


def _provider_options(model: str) -> dict[str, Any]:
    """Keep DeepSeek tool turns compatible with the frozen message contract."""
    if model.startswith("deepseek/"):
        return {"extra_body": {"thinking": {"type": "disabled"}}}
    return {}


class ModelGateway:
    def __init__(self, models: ModelsConfig, usage_recorder: UsageRecorder, tracer: Tracer | None = None) -> None:
        self._models = models
        self._usage = usage_recorder
        self._tracer = tracer or Tracer.off()

    async def reject(self, reply: ModelReply, reason: str) -> None:
        """Called by output checks: mark this reply's trace step REJECTED with the reason."""
        await self._tracer.reject(reply.trace_step_id, reason)

    async def complete(
        self,
        role: str,
        messages: list[ChatMessage],
        meta: ModelCallMeta,
        *,
        tools: list[ToolSpec] | None = None,
        json_output: bool = False,
    ) -> ModelReply:
        import litellm  # Keep the provider dependency lazy for configuration checks.

        cfg = self._models.roles[role]
        tool_dicts = (
            [{"type": "function", "function": {"name": t.name, "description": t.description, "parameters": t.parameters}}
             for t in tools]
            if tools else None
        )
        async with self._tracer.step(
            meta.request_id, "MODEL_CALL", role, nest=False, agent_run_id=meta.agent_run_id,
        ) as step:
            last_error: Exception | None = None
            for model in [cfg.primary, *cfg.fallbacks]:
                step.model = model
                started = time.monotonic()
                try:
                    resp = await litellm.acompletion(
                        model=model,
                        messages=[m.to_litellm() for m in messages],
                        tools=tool_dicts,
                        response_format={"type": "json_object"} if json_output else None,
                        max_tokens=cfg.max_output_tokens,
                        temperature=cfg.temperature,
                        **_provider_options(model),
                    )
                except Exception as e:  # noqa: BLE001 - Providers expose different exception families.
                    last_error = e
                    await self._usage.record_model_call(
                        meta, model=model, tokens=TokenUsage(), trace_step_id=step.id,
                        latency_ms=int((time.monotonic() - started) * 1000), status="FAILED",
                        error_code=type(e).__name__,
                    )
                    continue
                usage = normalize_usage(resp.usage)
                await self._usage.record_model_call(
                    meta, model=model, tokens=usage, trace_step_id=step.id,
                    latency_ms=int((time.monotonic() - started) * 1000), status="SUCCEEDED",
                )
                message = resp.choices[0].message
                reply = ModelReply(
                    model=model,
                    content=message.content,
                    tool_calls=[parse_tool_call(tc) for tc in (message.tool_calls or [])],
                    usage=usage,
                    trace_step_id=step.id,
                )
                step.output = _reply_output(reply)
                return reply
            raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "Model service is temporarily unavailable") from last_error

    def stream(self, role: str, messages: list[ChatMessage], meta: ModelCallMeta) -> AsyncIterator[str]:
        """Yield answer text and record usage when the stream ends or is closed."""
        return self._stream(role, messages, meta)

    async def _stream(
        self, role: str, messages: list[ChatMessage], meta: ModelCallMeta,
    ) -> AsyncIterator[str]:
        async with self._tracer.step(
            meta.request_id, "MODEL_CALL", role, nest=False, agent_run_id=meta.agent_run_id,
        ) as step:
            text: list[str] = []
            try:
                # aclosing: closing this stream must also close the attempts, so their usage is recorded.
                async with aclosing(self._stream_attempts(role, messages, meta, step)) as attempts:
                    async for chunk in attempts:
                        text.append(chunk)
                        yield chunk
            finally:
                step.output = {"content": clip("".join(text))}

    async def _stream_attempts(
        self, role: str, messages: list[ChatMessage], meta: ModelCallMeta, step: Step,
    ) -> AsyncGenerator[str]:
        import litellm

        cfg = self._models.roles[role]
        payload = [message.to_litellm() for message in messages]
        last_error: Exception | None = None
        for model in [cfg.primary, *cfg.fallbacks]:
            step.model = model
            started = time.monotonic()
            response: Any = None
            tokens = TokenUsage()
            has_usage = False
            emitted = False
            succeeded = False
            error_code: str | None = None
            try:
                response = await litellm.acompletion(
                    model=model, messages=payload, stream=True,
                    stream_options={"include_usage": True},
                    max_tokens=cfg.max_output_tokens, temperature=cfg.temperature,
                    **_provider_options(model),
                )
                async for chunk in response:
                    usage = _field(chunk, "usage")
                    if usage is not None:
                        # Usage snapshots are cumulative, not additive across chunks.
                        tokens = normalize_usage(usage)
                        has_usage = True
                    choices = _field(chunk, "choices")
                    if not choices:
                        continue
                    delta = _field(choices[0], "delta")
                    content = _field(delta, "content")
                    # Never forward reasoning, role markers, or tool-call fragments.
                    if isinstance(content, str) and content:
                        emitted = True
                        yield content
                if not has_usage:
                    raise _MissingStreamUsage("Model stream ended without usage data")
                succeeded = True
            except (asyncio.CancelledError, GeneratorExit) as error:
                error_code = type(error).__name__
                raise
            except Exception as error:  # noqa: BLE001 - Record provider and stream decoding failures.
                last_error = error
                error_code = type(error).__name__
            finally:
                try:
                    if response is not None:
                        await response.aclose()
                except Exception as error:  # noqa: BLE001 - Always record usage even if cleanup fails.
                    # Preserve an existing provider error if cleanup also fails.
                    if error_code is None:
                        last_error = error
                        error_code = type(error).__name__
                        succeeded = False
                finally:
                    # Recorder failures propagate; they must not trigger another model call.
                    await self._usage.record_model_call(
                        meta, model=model, tokens=tokens, trace_step_id=step.id,
                        latency_ms=int((time.monotonic() - started) * 1000),
                        status="SUCCEEDED" if succeeded else "FAILED", error_code=error_code,
                    )
            if succeeded:
                return
            if emitted:
                break
        raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "Model service is temporarily unavailable") from last_error
