"""工作区管理员检查：GET /api/v1/workspaces/{workspaceId}/admin-access。

OWNER 或 ADMIN 返回 200，否则 403。统计接口 scope=workspace 时调用（billing 文档 3.4）。
"""

from uuid import UUID

import httpx

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.tools.outbound_auth.forward_user_headers import SERVICE_IDENTITY


class WorkspaceAdminChecker:
    def __init__(self, http_client: httpx.AsyncClient, core_service_url: str, timeout_seconds: float = 5) -> None:
        self._http = http_client
        self._base_url = core_service_url.rstrip("/")
        self._timeout = timeout_seconds

    async def require(self, user: UserContext, workspace_id: UUID) -> None:
        headers = {"X-User-Id": str(user.user_id), "X-Username": SERVICE_IDENTITY, "X-Trace-Id": user.trace_id}
        try:
            response = await self._http.get(
                f"{self._base_url}/api/v1/workspaces/{workspace_id}/admin-access",
                headers=headers, timeout=self._timeout,
            )
            if response.status_code in (403, 404):
                raise AiError(ErrorCode.WORKSPACE_ADMIN_REQUIRED, "Workspace administrator access is required")
            response.raise_for_status()
        except httpx.HTTPError as e:
            raise AiError(
                ErrorCode.UPSTREAM_UNAVAILABLE, "Workspace access cannot be verified right now; please try again",
            ) from e
