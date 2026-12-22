"""Demo A 实现：信任 Gateway 注入的身份请求头，不自己验 JWT。

Gateway 会先删掉客户端伪造的同名请求头，再按 JWT 重新注入；
ai-orchestrator 不对外映射端口，只有 Gateway 能访问到它。
"""

from uuid import UUID

from fastapi import Request

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.core.tracing import current_trace_id
from ai_orchestrator.identity.base import UserContext, identity_providers


@identity_providers.register("gateway_headers")
class GatewayHeadersIdentity:
    async def authenticate(self, request: Request) -> UserContext:
        if request.headers.get("X-Auth-Source") != "gateway":
            raise AiError(ErrorCode.UNAUTHENTICATED, "The request did not come through the Gateway")
        raw_user_id = request.headers.get("X-User-Id")
        try:
            user_id = UUID(raw_user_id or "")
        except ValueError:
            raise AiError(ErrorCode.UNAUTHENTICATED, "A valid user identity is missing") from None
        return UserContext(
            user_id=user_id,
            username=request.headers.get("X-Username"),
            trace_id=request.headers.get("X-Trace-Id") or current_trace_id(),
        )
