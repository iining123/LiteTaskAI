from datetime import UTC, datetime
from decimal import ROUND_CEILING, Decimal
from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from billing_service.quota.models import Admit

Count = Annotated[int, Field(strict=True, ge=0, le=9007199254740991)]
KNOWN_REASONS = {"ANSWER_SAVED", "USER_CANCELLED", "REQUEST_FAILED", "STALE_REQUEST", "ADMISSION_FAILED"}


class WireModel(BaseModel):
    model_config = ConfigDict(strict=True, extra="ignore")


class TokenUsage(WireModel):
    inputCacheHit: Count
    inputCacheMiss: Count
    output: Count
    reasoning: Count


class UsageStep(WireModel):
    kind: Literal["MODEL", "TOOL"]
    tokens: TokenUsage
    latencyMs: Count
    status: str
    agentId: str | None = None
    agentRunId: str | None = None
    model: str | None = None
    provider: str | None = None
    toolId: str | None = None
    dimensions: dict = Field(default_factory=dict)
    metered: bool = True
    estimated: bool = False


class UsageRecorded(WireModel):
    schemaVersion: Annotated[int, Field(strict=True, ge=1, le=1)]
    requestId: UUID
    workspaceId: UUID
    userId: UUID
    reservationId: str | None
    capability: Literal["AI_REQUEST"]
    origin: Literal["AI"]
    mode: str
    status: Literal["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"]
    terminationReason: str
    startedAt: datetime
    finishedAt: datetime
    totals: TokenUsage
    steps: list[UsageStep]

    @field_validator("requestId", "workspaceId", "userId", mode="before")
    @classmethod
    def uuid_value(cls, value):
        return Admit.uuid_string(value)

    @field_validator("startedAt", "finishedAt", mode="before")
    @classmethod
    def utc_value(cls, value):
        if isinstance(value, str):
            value = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if (
            not isinstance(value, datetime)
            or value.tzinfo is None
            or value.utcoffset() != UTC.utcoffset(None)
        ):
            raise ValueError("must be a UTC timestamp")
        return value

    @model_validator(mode="after")
    def ordered_times(self):
        if self.finishedAt < self.startedAt:
            raise ValueError("finishedAt precedes startedAt")
        return self


def weighted_tokens(tokens, weights):
    amount = sum(
        Decimal(str(weight)) * count
        for weight, count in zip(
            (weights.input_cache_hit, weights.input_cache_miss, weights.output, weights.reasoning),
            (tokens.inputCacheHit, tokens.inputCacheMiss, tokens.output, tokens.reasoning),
            strict=True,
        )
    )
    result = int(amount.to_integral_value(rounding=ROUND_CEILING))
    if result > 9007199254740991:
        raise ValueError("Weighted usage exceeds the Redis exact integer range")
    return result


def payer_for(event, policy):
    if event.terminationReason not in KNOWN_REASONS or event.terminationReason in policy.policy.platform_pays:
        return "PLATFORM_LOSS", "PLATFORM"
    if event.status in policy.policy.charge_on:
        return "SETTLE", "CUSTOMER"
    return "NOT_CHARGED", "NONE"


def unknown_fields(payload):
    result = [key for key in payload if key not in UsageRecorded.model_fields]
    for key in payload.get("totals", {}):
        if key not in TokenUsage.model_fields:
            result.append("totals." + key)
    for index, step in enumerate(payload.get("steps", [])):
        for key in step:
            if key not in UsageStep.model_fields:
                result.append(f"steps.{index}.{key}")
        for key in step.get("tokens", {}):
            if key not in TokenUsage.model_fields:
                result.append(f"steps.{index}.tokens.{key}")
    return sorted(result)
