from dataclasses import dataclass
from typing import Any
from uuid import UUID

import httpx

from billing_service.errors import BillingError

_ROLES = {"OWNER", "ADMIN", "MEMBER", "VIEWER"}


@dataclass(frozen=True)
class Caller:
    user_id: UUID
    username: str
    trace_id: str

    def headers(self) -> dict[str, str]:
        return {
            "X-Auth-Source": "gateway",
            "X-User-Id": str(self.user_id),
            "X-Username": self.username,
            "X-Trace-Id": self.trace_id,
        }


@dataclass(frozen=True)
class WorkspaceAccess:
    owner_id: UUID
    role: str


class CoreIdentity:
    def __init__(self, http: httpx.AsyncClient, base_url: str, events: Any) -> None:
        self._http = http
        self._base_url = base_url.rstrip("/")
        self._events = events

    def _record(
        self, workspace_id: UUID, caller: Caller, endpoint: str, status: int | None, outcome: str
    ) -> None:
        self._events.record(
            point="billing.permission_check",
            outcome=outcome,
            trace_id=caller.trace_id,
            workspace_id=workspace_id,
            user_id=caller.user_id,
            detail={"endpoint": endpoint, "httpStatus": status},
        )

    def _unavailable(
        self, workspace_id: UUID, caller: Caller, endpoint: str, status: int | None
    ) -> BillingError:
        self._record(workspace_id, caller, endpoint, status, "ERROR")
        return BillingError(50301, "Workspace service is unavailable.")

    def _denied(
        self, workspace_id: UUID, caller: Caller, endpoint: str, status: int, code: int
    ) -> BillingError:
        self._record(workspace_id, caller, endpoint, status, "DENY")
        message = (
            "Workspace administrator access is required."
            if code == 40302
            else "Workspace membership is required."
        )
        return BillingError(code, message)

    async def _get(
        self,
        workspace_id: UUID,
        caller: Caller,
        endpoint: str,
        denied_code: int,
        params: dict[str, int] | None = None,
    ) -> Any:
        try:
            response = await self._http.get(
                self._base_url + endpoint,
                headers=caller.headers(),
                params=params,
                timeout=5.0,
                follow_redirects=False,
            )
        except httpx.RequestError:
            raise self._unavailable(workspace_id, caller, endpoint, None) from None
        if response.status_code == 403:
            raise self._denied(workspace_id, caller, endpoint, 403, denied_code)
        if response.status_code != 200:
            raise self._unavailable(workspace_id, caller, endpoint, response.status_code)
        try:
            body = response.json()
        except ValueError:
            raise self._unavailable(workspace_id, caller, endpoint, 200) from None
        if (
            not isinstance(body, dict)
            or type(body.get("code")) is not int
            or body["code"] != 0
            or "data" not in body
            or not isinstance(body.get("message"), str)
            or not isinstance(body.get("traceId"), str)
        ):
            raise self._unavailable(workspace_id, caller, endpoint, 200)
        return body["data"]

    @staticmethod
    def _uuid(value: object) -> UUID:
        if not isinstance(value, str):
            raise ValueError("Expected a UUID string")
        parsed = UUID(value)
        if str(parsed) != value:
            raise ValueError("Expected a canonical UUID string")
        return parsed

    async def workspace(self, workspace_id: UUID, caller: Caller) -> WorkspaceAccess:
        endpoint = f"/api/v1/workspaces/{workspace_id}"
        data = await self._get(workspace_id, caller, endpoint, 40303)
        try:
            if not isinstance(data, dict) or self._uuid(data.get("id")) != workspace_id:
                raise ValueError("Invalid workspace identity")
            owner_id = self._uuid(data.get("ownerId"))
            role = data.get("currentUserRole")
            if not isinstance(role, str) or role not in _ROLES:
                raise ValueError("Invalid workspace role")
        except ValueError:
            raise self._unavailable(workspace_id, caller, endpoint, 200) from None
        return WorkspaceAccess(owner_id=owner_id, role=role)

    async def admin(self, workspace_id: UUID, caller: Caller) -> WorkspaceAccess:
        access = await self.workspace(workspace_id, caller)
        endpoint = f"/api/v1/workspaces/{workspace_id}/admin-access"
        data = await self._get(workspace_id, caller, endpoint, 40302)
        if data is not True:
            raise self._unavailable(workspace_id, caller, endpoint, 200)
        if access.role not in {"OWNER", "ADMIN"}:
            raise self._denied(workspace_id, caller, endpoint, 200, 40302)
        return access

    async def member(self, workspace_id: UUID, target_id: UUID, caller: Caller) -> dict[str, Any]:
        endpoint = f"/api/v1/workspaces/{workspace_id}/members"
        page = 1
        seen: set[UUID] = set()
        while True:
            data = await self._get(workspace_id, caller, endpoint, 40303, {"page": page, "size": 100})
            try:
                if not isinstance(data, dict) or not isinstance(data.get("items"), list):
                    raise ValueError("Invalid members page")
                if any(type(data.get(name)) is not int for name in ("page", "size", "total", "totalPages")):
                    raise ValueError("Invalid pagination types")
                size, total, total_pages = data["size"], data["total"], data["totalPages"]
                if (
                    data["page"] != page
                    or size < 1
                    or total < 0
                    or total_pages != (total + size - 1) // size
                    or type(data.get("hasNext")) is not bool
                    or data["hasNext"] != (page < total_pages)
                    or len(data["items"]) > size
                    or len(data["items"]) > total
                    or (data["hasNext"] and not data["items"])
                ):
                    raise ValueError("Invalid pagination values")
                matched = None
                for item in data["items"]:
                    if not isinstance(item, dict):
                        raise ValueError("Invalid member")
                    user_id = self._uuid(item.get("userId"))
                    if (
                        self._uuid(item.get("workspaceId")) != workspace_id
                        or not isinstance(item.get("role"), str)
                        or item["role"] not in _ROLES
                        or user_id in seen
                    ):
                        raise ValueError("Invalid member identity")
                    seen.add(user_id)
                    if user_id == target_id:
                        matched = item
            except ValueError:
                raise self._unavailable(workspace_id, caller, endpoint, 200) from None
            if matched is not None:
                return matched
            if not data["hasNext"]:
                raise self._denied(workspace_id, caller, endpoint, 200, 40303)
            page += 1
