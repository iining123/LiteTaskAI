"""项目权限检查，并取得 workspaceId。

1. GET /api/v1/projects/{projectId}/access：有权限返回 ApiResponse{data: true}，否则 403。
2. GET /internal/api/v1/projects/{projectId}/workspace-id：返回 ApiResponse{data: {workspaceId}}。

只用来在入口处尽早拒绝无权限请求；真正的数据权限仍由每个业务 API 按用户本人身份判断。
"""

from dataclasses import dataclass
from uuid import UUID

import httpx

from ai_orchestrator.core.errors import AiError, ErrorCode
from ai_orchestrator.identity.base import UserContext
from ai_orchestrator.tools.outbound_auth.forward_user_headers import SERVICE_IDENTITY


@dataclass(frozen=True)
class ProjectAccess:
    project_id: UUID
    workspace_id: UUID


class ProjectAccessChecker:
    def __init__(self, http_client: httpx.AsyncClient, core_service_url: str, timeout_seconds: float = 5) -> None:
        self._http = http_client
        self._base_url = core_service_url.rstrip("/")
        self._timeout = timeout_seconds

    async def require(self, user: UserContext, project_id: UUID) -> ProjectAccess:
        headers = {"X-User-Id": str(user.user_id), "X-Username": SERVICE_IDENTITY, "X-Trace-Id": user.trace_id}
        try:
            access = await self._http.get(
                f"{self._base_url}/api/v1/projects/{project_id}/access", headers=headers, timeout=self._timeout
            )
            if access.status_code in (403, 404):
                raise AiError(ErrorCode.PROJECT_FORBIDDEN, "You do not have access to this project")
            access.raise_for_status()
            ws = await self._http.get(
                f"{self._base_url}/internal/api/v1/projects/{project_id}/workspace-id",
                headers=headers,
                timeout=self._timeout,
            )
            ws.raise_for_status()
            workspace_id = UUID(ws.json()["data"]["workspaceId"])
        except httpx.HTTPError as e:
            raise AiError(ErrorCode.UPSTREAM_UNAVAILABLE, "Project access cannot be verified right now; please try again") from e
        return ProjectAccess(project_id=project_id, workspace_id=workspace_id)
