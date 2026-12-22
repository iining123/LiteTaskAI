from dataclasses import FrozenInstanceError
from uuid import UUID, uuid4

import httpx
import pytest

from billing_service.errors import BillingError
from billing_service.identity import Caller, CoreIdentity


@pytest.fixture
def caller():
    return Caller(uuid4(), "test-user", "trace-identity")


class Events:
    def __init__(self):
        self.items = []

    def record(self, **event):
        self.items.append(event)


def response(data):
    return httpx.Response(200, json={"code": 0, "message": "success", "data": data, "traceId": "core-trace"})


def workspace(workspace_id, owner_id, role):
    return {"id": str(workspace_id), "ownerId": str(owner_id), "currentUserRole": role}


def member(workspace_id, user_id, role="MEMBER"):
    return {"id": str(uuid4()), "workspaceId": str(workspace_id), "userId": str(user_id), "role": role}


def page(items, number=1, total=None, size=100):
    total = len(items) if total is None else total
    pages = (total + size - 1) // size
    return {
        "items": items,
        "page": number,
        "size": size,
        "total": total,
        "totalPages": pages,
        "hasNext": number < pages,
    }


def test_caller_headers_and_immutability(caller):
    assert caller.headers() == {
        "X-Auth-Source": "gateway",
        "X-User-Id": str(caller.user_id),
        "X-Username": "test-user",
        "X-Trace-Id": "trace-identity",
    }
    with pytest.raises(FrozenInstanceError):
        caller.username = "changed"


@pytest.mark.parametrize("role", ["OWNER", "ADMIN", "MEMBER", "VIEWER"])
@pytest.mark.asyncio
async def test_workspace_access_and_headers(caller, role):
    workspace_id, owner_id = uuid4(), uuid4()
    events = Events()

    def handle(request):
        assert request.url.path == f"/api/v1/workspaces/{workspace_id}"
        for name, value in caller.headers().items():
            assert request.headers[name] == value
        return response(workspace(workspace_id, owner_id, role))

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        access = await CoreIdentity(http, "http://core/", events).workspace(workspace_id, caller)
    assert access.owner_id == owner_id
    assert access.role == role
    assert events.items == []
    with pytest.raises(FrozenInstanceError):
        access.role = "OWNER"


@pytest.mark.parametrize("role", ["OWNER", "ADMIN"])
@pytest.mark.asyncio
async def test_admin_requires_both_workspace_and_admin_endpoint(caller, role):
    workspace_id = uuid4()
    paths = []

    def handle(request):
        paths.append(request.url.path)
        if request.url.path.endswith("admin-access"):
            return response(True)
        return response(workspace(workspace_id, caller.user_id, role))

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        access = await CoreIdentity(http, "http://core", Events()).admin(workspace_id, caller)
    assert access.role == role
    assert paths == [f"/api/v1/workspaces/{workspace_id}", f"/api/v1/workspaces/{workspace_id}/admin-access"]


@pytest.mark.parametrize("admin_reply", [False, 1, "true", {}, None])
@pytest.mark.asyncio
async def test_admin_malformed_success_is_unavailable(caller, admin_reply):
    workspace_id = uuid4()
    events = Events()

    def handle(request):
        return response(
            admin_reply
            if request.url.path.endswith("admin-access")
            else workspace(workspace_id, caller.user_id, "ADMIN")
        )

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).admin(workspace_id, caller)
    assert caught.value.code == 50301
    assert events.items[-1]["outcome"] == "ERROR"


@pytest.mark.parametrize("role", ["MEMBER", "VIEWER"])
@pytest.mark.asyncio
async def test_admin_does_not_trust_inconsistent_role(caller, role):
    workspace_id = uuid4()
    events = Events()

    def handle(request):
        return response(
            True if request.url.path.endswith("admin-access") else workspace(workspace_id, uuid4(), role)
        )

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).admin(workspace_id, caller)
    assert caught.value.code == 40302
    assert events.items[-1]["outcome"] == "DENY"


@pytest.mark.asyncio
async def test_target_member_on_second_page_uses_user_id(caller):
    workspace_id, target_id = uuid4(), uuid4()
    first = [member(workspace_id, uuid4()) for _ in range(100)]
    target = member(workspace_id, target_id, "OWNER")
    requests = []

    def handle(request):
        number = int(request.url.params["page"])
        requests.append(number)
        assert request.url.params["size"] == "100"
        return response(page(first if number == 1 else [target], number=number, total=101))

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        result = await CoreIdentity(http, "http://core", Events()).member(workspace_id, target_id, caller)
    assert result == target
    assert UUID(result["id"]) != target_id
    assert requests == [1, 2]


@pytest.mark.asyncio
async def test_membership_row_id_does_not_grant_access(caller):
    workspace_id = uuid4()
    item = member(workspace_id, uuid4())
    events = Events()
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: response(page([item])))) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).member(workspace_id, UUID(item["id"]), caller)
    assert caught.value.code == 40303
    assert events.items[-1]["outcome"] == "DENY"


@pytest.mark.parametrize("operation", ["workspace", "admin", "member"])
@pytest.mark.asyncio
async def test_forbidden_status_maps_to_billing_errors(caller, operation):
    workspace_id = uuid4()
    events = Events()

    def handle(request):
        if operation == "admin" and not request.url.path.endswith("admin-access"):
            return response(workspace(workspace_id, uuid4(), "MEMBER"))
        return httpx.Response(403, json={"code": 403001, "message": "Permission denied", "data": None})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        identity = CoreIdentity(http, "http://core", events)
        with pytest.raises(BillingError) as caught:
            if operation == "member":
                await identity.member(workspace_id, uuid4(), caller)
            else:
                await getattr(identity, operation)(workspace_id, caller)
    assert caught.value.code == (40302 if operation == "admin" else 40303)
    event = events.items[-1]
    assert event["point"] == "billing.permission_check"
    assert event["outcome"] == "DENY"
    assert event["detail"]["httpStatus"] == 403
    assert event["trace_id"] == caller.trace_id
    assert set(event["detail"]) == {"endpoint", "httpStatus"}


@pytest.mark.parametrize("status", [401, 404, 429, 500, 503, 302])
@pytest.mark.asyncio
async def test_downstream_http_errors_are_unavailable(caller, status):
    events = Events()
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: httpx.Response(status))) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).workspace(uuid4(), caller)
    assert caught.value.code == 50301
    assert events.items[-1]["outcome"] == "ERROR"
    assert events.items[-1]["detail"]["httpStatus"] == status


@pytest.mark.asyncio
async def test_timeout_is_unavailable_without_logging_exception(caller):
    events = Events()

    def handle(request):
        raise httpx.ReadTimeout("private details", request=request)

    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).workspace(uuid4(), caller)
    assert caught.value.code == 50301
    assert events.items[-1]["detail"]["httpStatus"] is None
    assert "private details" not in str(events.items)


@pytest.mark.parametrize(
    "body",
    [
        [],
        None,
        {},
        {"code": 0, "data": True},
        {"code": False, "message": "success", "data": True, "traceId": "t"},
        {"code": 403001, "message": "Denied", "data": None, "traceId": "t"},
    ],
)
@pytest.mark.asyncio
async def test_invalid_envelope_is_unavailable(caller, body):
    events = Events()
    async with httpx.AsyncClient(
        transport=httpx.MockTransport(lambda _: httpx.Response(200, json=body))
    ) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).workspace(uuid4(), caller)
    assert caught.value.code == 50301
    assert events.items[-1]["outcome"] == "ERROR"


@pytest.mark.parametrize(
    "field,value",
    [("id", str(uuid4())), ("ownerId", "invalid"), ("currentUserRole", None), ("currentUserRole", "ROOT")],
)
@pytest.mark.asyncio
async def test_invalid_workspace_payload_is_unavailable(caller, field, value):
    workspace_id = uuid4()
    data = workspace(workspace_id, caller.user_id, "OWNER")
    data[field] = value
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: response(data))) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", Events()).workspace(workspace_id, caller)
    assert caught.value.code == 50301


@pytest.mark.parametrize(
    "field,value",
    [("page", 0), ("size", 0), ("total", True), ("totalPages", 2), ("hasNext", "false"), ("items", {})],
)
@pytest.mark.asyncio
async def test_invalid_pagination_is_unavailable(caller, field, value):
    data = page([])
    data[field] = value
    events = Events()
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: response(data))) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", events).member(uuid4(), uuid4(), caller)
    assert caught.value.code == 50301


@pytest.mark.asyncio
async def test_all_items_are_validated_before_accepting_target(caller):
    workspace_id, target_id = uuid4(), uuid4()
    items = [member(workspace_id, target_id), {"userId": "invalid"}]
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda _: response(page(items)))) as http:
        with pytest.raises(BillingError) as caught:
            await CoreIdentity(http, "http://core", Events()).member(workspace_id, target_id, caller)
    assert caught.value.code == 50301
