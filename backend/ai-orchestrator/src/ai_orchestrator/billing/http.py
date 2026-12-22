"""Synchronous billing boundary; usage settlement is handled separately by P5."""

import asyncio
import logging
import time
from typing import Any, Literal

import httpx
from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from ai_orchestrator.billing.events import BillingEvents
from ai_orchestrator.billing.port import AdmitRequest, AdmitResult, ExtendResult, billing_providers
from ai_orchestrator.core.config_models import ServiceConfig
from ai_orchestrator.core.errors import ConfigError
from ai_orchestrator.core.tracing import current_trace_id

log = logging.getLogger(__name__)


class AdmitResponse(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    decision: Literal["ALLOW", "DENY"]
    reservationId: str | None
    allowedTokens: int | None = Field(ge=0)
    reasonCode: Literal[40201, 40203] | None
    periodKey: str | None
    policyVersion: str

    @model_validator(mode="after")
    def decision_fields(self) -> "AdmitResponse":
        if self.decision == "ALLOW" and self.reasonCode is not None:
            raise ValueError("ALLOW must not have reasonCode")
        if self.decision == "DENY" and (self.reservationId is not None or self.allowedTokens is not None):
            raise ValueError("DENY must not have a reservation or allowedTokens")
        return self


class ExtendResponse(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    decision: Literal["ALLOW", "DENY"]
    grantedTokens: int = Field(ge=0)
    reasonCode: Literal[40201, 40203] | None


@billing_providers.register("http")
class HttpBilling:
    # A repeated requestId returns the original reservation, never a temporary hold.
    idempotent_admission = True

    def __init__(self) -> None:
        self._client: httpx.AsyncClient | None = None
        self._service: ServiceConfig | None = None
        self._events = BillingEvents()

    def configure(self, client: httpx.AsyncClient, service: ServiceConfig, events: BillingEvents) -> None:
        self._client, self._service, self._events = client, service, events

    async def _post(self, operation: str, payload: dict[str, Any]) -> httpx.Response:
        if self._client is None or self._service is None:
            raise ConfigError("HTTP billing must be configured with billing-service from services.yaml")
        timeout = self._service.timeout_ms / 1000
        # Bound the entire call as well as individual HTTP phases.
        async with asyncio.timeout(timeout):
            return await self._client.post(
                f"{self._service.base_url.rstrip('/')}/internal/v1/{operation}",
                json=payload,
                headers={"X-Trace-Id": current_trace_id(), "X-Request-Source": "ai-orchestrator"},
                timeout=timeout,
            )

    async def admit(self, req: AdmitRequest) -> AdmitResult:
        started = time.monotonic()
        status: int | None = None
        outcome = "OK"
        error: str | None = None
        fields: Any = []
        fatal_error: httpx.HTTPStatusError | None = None
        result = AdmitResult("ALLOW")
        try:
            response = await self._post("admit", {
                "requestId": str(req.request_id), "workspaceId": str(req.workspace_id),
                "userId": str(req.user_id), "capability": req.capability,
                "mode": req.mode, "requestedTokens": req.max_tokens,
            })
            status = response.status_code
            if status == 400:
                outcome, error = "CONTRACT_ERROR", "billing returned 400"
                try:
                    data = response.json().get("data")
                    fields = data.get("fields", []) if isinstance(data, dict) else []
                except (ValueError, AttributeError):
                    pass
            else:
                response.raise_for_status()
                parsed = AdmitResponse.model_validate(response.json())
                result = AdmitResult(parsed.decision, parsed.reservationId, parsed.allowedTokens,
                                     parsed.reasonCode, parsed.periodKey, parsed.policyVersion)
                outcome = "DENY" if parsed.decision == "DENY" else "OK"
        except httpx.HTTPStatusError as exc:
            if exc.response.status_code < 500:
                fatal_error = exc
                outcome, error = "CONTRACT_ERROR", f"HTTP {exc.response.status_code}"
            else:
                outcome, error = "FAIL_OPEN", f"HTTP {exc.response.status_code}"
        except (httpx.RequestError, TimeoutError) as exc:
            outcome, error = "FAIL_OPEN", type(exc).__name__
        except (ValidationError, ValueError) as exc:
            outcome, error = "CONTRACT_ERROR", type(exc).__name__
            if isinstance(exc, ValidationError):
                fields = [{"path": ".".join(map(str, e["loc"])), "problem": e["msg"]}
                          for e in exc.errors()]
        if outcome in {"FAIL_OPEN", "CONTRACT_ERROR"} and fatal_error is None:
            log.warning("billing_fail_open outcome=%s error=%s", outcome, error)
        self._events.emit("orch.billing.admit", outcome, {
            "requestedTokens": req.max_tokens, "allowedTokens": result.allowed_tokens,
            "reasonCode": result.reason_code, "httpStatus": status, "error": error, "fields": fields,
        }, request_id=req.request_id, workspace_id=req.workspace_id, user_id=req.user_id,
            reservation_id=result.reservation_id, latency_ms=int((time.monotonic() - started) * 1000))
        if fatal_error is not None:
            raise fatal_error
        return result

    async def release(self, reservation_id: str, reason: str) -> None:
        started = time.monotonic()
        status: int | None = None
        error: str | None = None
        try:
            response = await self._post("release", {"reservationId": reservation_id, "reason": reason})
            status = response.status_code
            response.raise_for_status()
        except (httpx.HTTPError, TimeoutError) as exc:
            error = type(exc).__name__
        self._events.emit("orch.billing.release", "ERROR" if error else "OK", {
            "reason": reason, "httpStatus": status, "error": error,
        }, reservation_id=reservation_id, latency_ms=int((time.monotonic() - started) * 1000))

    async def extend(self, reservation_id: str, requested_tokens: int, seq: int) -> ExtendResult:
        response = await self._post("extend", {
            "reservationId": reservation_id, "extendSeq": seq, "requestedTokens": requested_tokens,
        })
        response.raise_for_status()
        parsed = ExtendResponse.model_validate(response.json())
        return ExtendResult(parsed.decision, parsed.grantedTokens, parsed.reasonCode)
