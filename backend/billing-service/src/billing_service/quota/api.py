from fastapi import APIRouter, Depends, Request, Response

from billing_service.errors import BillingError
from billing_service.quota.models import Admit, Confirm, Extend, Release

router = APIRouter(prefix="/internal/v1")


def internal(request: Request):
    if not request.headers.get("X-Trace-Id"):
        raise BillingError(
            40001, "X-Trace-Id is required.", {"fields": [{"path": "X-Trace-Id", "problem": "required"}]}
        )


@router.post("/admit", dependencies=[Depends(internal)])
async def admit(body: Admit, request: Request):
    return await request.app.state.container.quota.admit(body, request.state.trace_id)


@router.post("/extend", dependencies=[Depends(internal)])
async def extend(body: Extend, request: Request):
    return await request.app.state.container.quota.extend(body, request.state.trace_id)


@router.post("/release", status_code=204, dependencies=[Depends(internal)])
async def release(body: Release, request: Request):
    await request.app.state.container.quota.release(body, request.state.trace_id)
    return Response(status_code=204)


@router.post("/confirm", dependencies=[Depends(internal)])
async def confirm(body: Confirm, request: Request):
    return await request.app.state.container.quota.confirm(body, request.state.trace_id)
