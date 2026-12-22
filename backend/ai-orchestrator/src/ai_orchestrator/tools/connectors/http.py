"""通用 HTTP 连接器：所有 HTTP 类 Tool 共用这一段代码，按 tools.yaml 的 request 模板执行。"""

from typing import Any

import httpx

from ai_orchestrator.core.config_models import ServiceConfig, ToolConfig
from ai_orchestrator.tools.connectors.base import connectors
from ai_orchestrator.tools.context import ToolCallContext
from ai_orchestrator.tools.errors import ToolCallError
from ai_orchestrator.tools.outbound_auth.base import OutboundAuth
from ai_orchestrator.tools.templates import placeholders, render

_BODY_METHODS = {"POST", "PUT", "PATCH"}


@connectors.register("http")
class HttpConnector:
    def __init__(self, client: httpx.AsyncClient) -> None:
        self._client = client

    async def invoke(
        self,
        tool: ToolConfig,
        service: ServiceConfig,
        auth: OutboundAuth,
        args: dict[str, Any],
        ctx: ToolCallContext,
    ) -> Any:
        values = {**args, **ctx.template_vars()}  # 上下文变量优先，LLM 不能改写 projectId 等
        req = tool.request
        path = render(req.path, values)
        used = set(placeholders(req.path))

        query: dict[str, Any] = {}
        for key, raw in req.query.items():
            if isinstance(raw, str) and placeholders(raw):
                names = placeholders(raw)
                used.update(names)
                if all(values.get(n) is not None for n in names):
                    query[key] = render(raw, values)
            else:
                query[key] = raw

        body = None
        if req.method in _BODY_METHODS:
            fields = req.body_fields if req.body_fields is not None else [k for k in args if k not in used]
            body = {k: args[k] for k in fields if k in args}

        timeout = (tool.timeout_ms or service.timeout_ms) / 1000
        try:
            response = await self._client.request(
                req.method,
                service.base_url.rstrip("/") + path,
                params=query or None,
                json=body,
                headers=auth.headers(ctx),
                timeout=timeout,
            )
        except httpx.TimeoutException as e:
            raise ToolCallError("The business service timed out", retryable=True) from e
        except httpx.TransportError as e:
            raise ToolCallError("Cannot reach the business service", retryable=True) from e

        payload = _json_or_none(response)
        if response.status_code >= 400:
            message = (payload or {}).get("message") if isinstance(payload, dict) else None
            raise ToolCallError(
                message or f"The business service returned HTTP {response.status_code}",
                status_code=response.status_code,
                retryable=response.status_code >= 500,
            )
        return payload


def _json_or_none(response: httpx.Response) -> Any:
    try:
        return response.json()
    except ValueError:
        return None
