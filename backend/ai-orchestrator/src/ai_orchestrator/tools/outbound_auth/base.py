"""插件点 outbound_auth：调用下游服务时带什么身份。以后加服务令牌、API Key 都是新实现。"""

from collections.abc import Callable
from typing import Protocol

from ai_orchestrator.core.registry import Registry
from ai_orchestrator.tools.context import ToolCallContext


class OutboundAuth(Protocol):
    def headers(self, ctx: ToolCallContext) -> dict[str, str]: ...


# 构造约定：实现类无参数构造
outbound_auths: Registry[Callable[[], OutboundAuth]] = Registry("outbound_auth")
