"""Demo A 实现：与 Java ai-service 调用 core-service 的做法一致（内网信任）。"""

from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.outbound_auth.base import outbound_auths

SERVICE_IDENTITY = "ai-orchestrator"


@outbound_auths.register("forward_user_headers")
class ForwardUserHeaders:
    def headers(self, ctx: ToolCallContext) -> dict[str, str]:
        return {
            "X-User-Id": str(ctx.user.user_id),
            "X-Username": SERVICE_IDENTITY,
            "X-Trace-Id": ctx.user.trace_id,
        }
