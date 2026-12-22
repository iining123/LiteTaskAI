from collections.abc import Callable
from dataclasses import dataclass
from typing import Literal, Protocol
from uuid import UUID

from ai_orchestrator.core.registry import Registry


@dataclass(frozen=True)
class AdmitRequest:
    request_id: UUID
    workspace_id: UUID
    user_id: UUID
    capability: str
    mode: str
    max_tokens: int


@dataclass(frozen=True)
class AdmitResult:
    decision: Literal["ALLOW", "DENY"]
    reservation_id: str | None = None
    # 按 token 计价且余额不足时，Billing 只批准剩余量；实际上限取 min(预算, allowed_tokens)
    allowed_tokens: int | None = None
    reason_code: int | None = None
    period_key: str | None = None
    policy_version: str | None = None


@dataclass(frozen=True)
class ExtendResult:
    decision: Literal["ALLOW", "DENY"]
    granted_tokens: int
    reason_code: int | None = None


class BillingPort(Protocol):
    """同步部分：准入与释放。结算走 MQ 事件 ai.usage.recorded，不在这里。"""

    async def admit(self, req: AdmitRequest) -> AdmitResult: ...

    async def release(self, reservation_id: str, reason: str) -> None: ...

    async def extend(self, reservation_id: str, requested_tokens: int, seq: int) -> ExtendResult: ...


# 构造约定：实现类无参数构造
billing_providers: Registry[Callable[[], BillingPort]] = Registry("billing")
