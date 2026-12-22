"""Demo A 实现：永远放行，不预扣。用量照常全量记录。"""

from ai_orchestrator.billing.port import AdmitRequest, AdmitResult, ExtendResult, billing_providers


@billing_providers.register("noop")
class NoopBilling:
    async def admit(self, req: AdmitRequest) -> AdmitResult:
        return AdmitResult(decision="ALLOW")

    async def release(self, reservation_id: str, reason: str) -> None:
        return None

    async def extend(self, reservation_id: str, requested_tokens: int, seq: int) -> ExtendResult:
        return ExtendResult("ALLOW", requested_tokens)
