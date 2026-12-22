"""Write one usage_records row for each model or Tool call.

Only Model Gateway and Tool Runtime call this module; other modules must not
write usage records directly.
"""

from typing import Any

from ai_orchestrator.contracts.common import TokenUsage
from ai_orchestrator.model_gateway.types import ModelCallMeta
from ai_orchestrator.persistence.models import UsageRecord
from ai_orchestrator.persistence.repositories.usage import UsageRepository
from ai_orchestrator.tools.context import ToolCallContext

# usage_records.dimensions key; a row with billable=false is the platform's own cost (memory spec 7.4)
NON_BILLABLE = "billable"


PURPOSE = "purpose"  # usage_records.dimensions key: which memory step a platform-cost call served


def _dimensions(meta: ModelCallMeta) -> dict[str, Any]:
    """Non-billable rows say so, and say what they were for, so their tokens can still be added up."""
    dimensions: dict[str, Any] = {} if meta.billable else {NON_BILLABLE: False}
    if meta.purpose:
        dimensions[PURPOSE] = meta.purpose
    return dimensions


class UsageRecorder:
    def __init__(self, repository: UsageRepository) -> None:
        self._repo = repository

    async def record_model_call(
        self,
        meta: ModelCallMeta,
        *,
        model: str,
        tokens: TokenUsage,
        latency_ms: int,
        status: str,  # SUCCEEDED / FAILED
        error_code: str | None = None,
        trace_step_id: int | None = None,
    ) -> None:
        """Extract the provider from LiteLLM names such as provider/model."""
        await self._repo.add(
            UsageRecord(
                request_id=meta.request_id,
                agent_run_id=meta.agent_run_id,
                user_id=meta.user_id,
                workspace_id=meta.workspace_id,
                project_id=meta.project_id,
                kind="MODEL",
                agent_id=meta.agent_id,
                model=model,
                provider=model.split("/", 1)[0],
                tool_id=None,
                input_cache_hit_tokens=tokens.input_cache_hit,
                input_cache_miss_tokens=tokens.input_cache_miss,
                output_tokens=tokens.output,
                reasoning_tokens=tokens.reasoning,
                latency_ms=latency_ms,
                status=status,
                error_code=error_code,
                dimensions=_dimensions(meta),
                trace_step_id=trace_step_id,
            )
        )

    async def record_tool_call(
        self,
        ctx: ToolCallContext,
        *,
        tool_id: str,
        latency_ms: int,
        status: str,  # SUCCEEDED / FAILED
        error_code: str | None = None,
        trace_step_id: int | None = None,
        tokens: TokenUsage | None = None,  # Only when the Tool reports its own model usage
        metered: bool = True,  # False: the Tool used tokens that are not counted here
    ) -> None:
        tokens = tokens or TokenUsage()
        await self._repo.add(
            UsageRecord(
                request_id=ctx.request_id,
                agent_run_id=ctx.agent_run_id,
                user_id=ctx.user.user_id,
                workspace_id=ctx.workspace_id,
                project_id=ctx.project_id,
                kind="TOOL",
                agent_id=ctx.agent_id,
                model=None,
                provider=None,
                tool_id=tool_id,
                input_cache_hit_tokens=tokens.input_cache_hit,
                input_cache_miss_tokens=tokens.input_cache_miss,
                output_tokens=tokens.output,
                reasoning_tokens=tokens.reasoning,
                latency_ms=latency_ms,
                status=status,
                error_code=error_code,
                dimensions={} if metered else {"metered": False},
                trace_step_id=trace_step_id,
            )
        )
