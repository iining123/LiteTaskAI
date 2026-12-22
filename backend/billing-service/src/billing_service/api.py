from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import text

from billing_service.errors import BillingError
from billing_service.identity import Caller
from billing_service.policy.loader import PolicyLoadError

router = APIRouter()
base = "/api/v1/billing/workspaces/{workspace_id}"


class CapUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    cap: Annotated[int, Field(ge=0, le=9223372036854775807)] | None


class PlanUpdate(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    planName: Annotated[str, Field(min_length=1)]


def caller(request: Request) -> Caller:
    if request.headers.get("X-Auth-Source") != "gateway":
        raise BillingError(40101, "Gateway authentication is required.")
    try:
        user_id = UUID(request.headers.get("X-User-Id", ""))
    except ValueError as exc:
        raise BillingError(40101, "A valid user identity is required.") from exc
    return Caller(user_id, request.headers.get("X-Username", ""), request.state.trace_id)


@router.get("/health")
async def health(request: Request):
    container = request.app.state.container
    checks = {"database": False, "redis": False}
    try:
        async with container.engine.connect() as connection:
            await connection.execute(text("SELECT 1"))
            checks["database"] = True
    except Exception:
        pass
    try:
        checks["redis"] = bool(await container.redis.ping())
    except Exception:
        pass
    healthy = all(checks.values())
    return JSONResponse(
        {"status": "ok" if healthy else "unhealthy", "checks": checks}, status_code=200 if healthy else 503
    )


@router.get(base + "/overview")
async def overview(workspace_id: UUID, request: Request, user: Caller = Depends(caller)):
    container = request.app.state.container
    await container.identity.workspace(workspace_id, user)
    return await container.balances.overview(workspace_id, user.user_id)


@router.get(base + "/members")
async def members(workspace_id: UUID, request: Request, user: Caller = Depends(caller)):
    container = request.app.state.container
    await container.identity.admin(workspace_id, user)
    return await container.balances.members(workspace_id)


@router.put(base + "/member-caps/default")
async def default_cap(workspace_id: UUID, body: CapUpdate, request: Request, user: Caller = Depends(caller)):
    container = request.app.state.container
    await container.identity.admin(workspace_id, user)
    return await container.balances.set_cap(workspace_id, None, body.cap)


@router.put(base + "/member-caps/{user_id}")
async def member_cap(
    workspace_id: UUID, user_id: UUID, body: CapUpdate, request: Request, user: Caller = Depends(caller)
):
    container = request.app.state.container
    access = await container.identity.admin(workspace_id, user)
    target = await container.identity.member(workspace_id, user_id, user)
    if access.role == "ADMIN" and target["role"] == "OWNER":
        raise BillingError(40304, "Administrators cannot set a member cap for the workspace owner.")
    return await container.balances.set_cap(workspace_id, user_id, body.cap)


@router.post("/internal/v1/admin/policy/reload")
async def reload_policy(request: Request):
    try:
        policy = await request.app.state.container.policies.reload()
    except PolicyLoadError as exc:
        raise BillingError(
            40001,
            "Policy reload was rejected.",
            {"fields": [{"path": "policy", "problem": str(error)} for error in exc.errors]},
        ) from exc
    return {"version": policy.version}


@router.put("/internal/v1/admin/subscriptions/{workspace_id}")
async def subscription(workspace_id: UUID, body: PlanUpdate, request: Request):
    container = request.app.state.container
    row = await container.balances.change_plan(workspace_id, body.planName)
    return {
        "workspaceId": str(row.workspace_id),
        "planName": row.plan_name,
        "anchorDay": row.anchor_day,
        "timezone": row.timezone,
        "pendingPlanName": row.pending_plan_name,
        "pendingEffectiveAt": row.pending_effective_at,
    }


@router.get("/internal/v1/debug/events")
async def debug_events(request: Request, request_id: UUID | None = None, trace_id: str | None = None):
    if request_id is None and not trace_id:
        raise BillingError(
            40001,
            "A request_id or trace_id is required.",
            {"fields": [{"path": "query", "problem": "provide request_id or trace_id"}]},
        )
    return {"items": await request.app.state.container.event_repository.query(request_id, trace_id)}
