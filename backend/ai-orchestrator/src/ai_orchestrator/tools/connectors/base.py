"""插件点 connector：一个 Tool 如何被调用。Demo A 只有 http；以后可加 MCP、带 API Key 的第三方系统等。"""

from collections.abc import Callable
from typing import Any, Protocol

import httpx

from ai_orchestrator.core.config_models import ServiceConfig, ToolConfig
from ai_orchestrator.core.registry import Registry
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.outbound_auth.base import OutboundAuth


class Connector(Protocol):
    async def invoke(
        self,
        tool: ToolConfig,
        service: ServiceConfig,
        auth: OutboundAuth,
        args: dict[str, Any],
        ctx: ToolCallContext,
    ) -> Any:
        """返回解析后的响应体；失败抛 ToolCallError。"""
        ...


# 构造约定：实现类以 client=httpx.AsyncClient 构造（共用连接池）；不需要时忽略即可
ConnectorFactory = Callable[..., Connector]
connectors: Registry[ConnectorFactory] = Registry("connector")


def create_connector(name: str, *, client: httpx.AsyncClient) -> Connector:
    return connectors.get(name)(client=client)
