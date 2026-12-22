from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, Mock
from uuid import UUID

import pytest
from fastapi.testclient import TestClient
from redis.exceptions import ConnectionError as RedisConnectionError
from sqlalchemy.exc import SQLAlchemyError

from billing_service.errors import BillingError
from billing_service.identity import WorkspaceAccess
from billing_service.main import create_app
from billing_service.policy.loader import PolicyLoadError

WORKSPACE = UUID("1e188ccd-0aaa-4715-97e1-7f44b9f7ca01")
USER = UUID("3a2edcc4-99aa-4622-b670-b0eea93ec822")
OWNER = UUID("4fcfc44f-bb04-40ab-a219-b397da60f972")
TARGET = UUID("17c06252-f0e4-4cc5-b505-b236538644a1")
BASE = f"/api/v1/billing/workspaces/{WORKSPACE}"
HEADERS = {
    "X-Auth-Source": "gateway",
    "X-User-Id": str(USER),
    "X-Username": "tester",
    "X-Trace-Id": "trace-api-contract",
}


@pytest.fixture
def api():
    connection = AsyncMock()
    db_context = MagicMock()
    db_context.__aenter__.return_value = connection
    overview = {
        "planName": "free",
        "unit": "token",
        "period": {
            "key": "2026-11-03",
            "start": "2026-11-03T00:00:00+11:00",
            "nextResetAt": "2026-12-03T00:00:00+11:00",
            "timezone": "Australia/Sydney",
        },
        "workspace": {"limit": 200000, "used": 0, "held": 0, "available": 200000},
        "me": {"used": 0, "held": 0, "cap": None, "capSource": None, "available": None},
        "defaultMemberCap": None,
        "policyVersion": "2026-11-03.1",
    }
    runtime = SimpleNamespace(
        engine=SimpleNamespace(connect=Mock(return_value=db_context)),
        redis=SimpleNamespace(ping=AsyncMock(return_value=True)),
        identity=SimpleNamespace(
            workspace=AsyncMock(return_value=WorkspaceAccess(OWNER, "MEMBER")),
            admin=AsyncMock(return_value=WorkspaceAccess(OWNER, "ADMIN")),
            member=AsyncMock(return_value={"userId": str(TARGET), "role": "MEMBER"}),
        ),
        balances=SimpleNamespace(
            overview=AsyncMock(return_value=overview),
            members=AsyncMock(return_value={"periodKey": "2026-11-03", "items": []}),
            set_cap=AsyncMock(return_value={"cap": 1000}),
            refresh_workspace=AsyncMock(),
        ),
        policies=SimpleNamespace(reload=AsyncMock(return_value=SimpleNamespace(version="2026-11-03.2"))),
        subscriptions=SimpleNamespace(change_plan=AsyncMock()),
        event_repository=SimpleNamespace(query=AsyncMock(return_value=[])),
    )
    with TestClient(create_app(runtime)) as client:
        yield SimpleNamespace(client=client, runtime=runtime, connection=connection, db_context=db_context)


@pytest.mark.parametrize(
    "headers",
    [
        {},
        {"X-User-Id": str(USER)},
        {"X-Auth-Source": "ai-orchestrator", "X-User-Id": str(USER)},
        {"X-Auth-Source": "gateway"},
        {"X-Auth-Source": "gateway", "X-User-Id": "invalid"},
    ],
)
def test_gateway_identity_is_required_before_any_service_calls(api, headers):
    response = api.client.get(BASE + "/overview", headers=headers)
    assert response.status_code == 401
    assert response.json()["code"] == 40101
    assert response.json()["data"] is None
    api.runtime.identity.workspace.assert_not_awaited()
    api.runtime.balances.overview.assert_not_awaited()


def test_overview_returns_unwrapped_public_contract_with_trace(api):
    response = api.client.get(BASE + "/overview", headers=HEADERS)
    assert response.status_code == 200
    assert response.json() == api.runtime.balances.overview.return_value
    assert set(response.json()) == {
        "planName", "unit", "period", "workspace", "me", "defaultMemberCap", "policyVersion"
    }
    assert response.headers["X-Trace-Id"] == HEADERS["X-Trace-Id"]
    api.runtime.balances.overview.assert_awaited_once_with(WORKSPACE, USER)
    workspace, caller = api.runtime.identity.workspace.call_args.args
    assert workspace == WORKSPACE
    assert caller.user_id == USER
    assert caller.username == "tester"
    assert caller.trace_id == HEADERS["X-Trace-Id"]
    assert caller.headers() == HEADERS


@pytest.mark.parametrize("trace", [None, "", "a" * 129])
def test_missing_or_oversized_trace_generates_consistent_request_id(api, trace):
    headers = {name: value for name, value in HEADERS.items() if name != "X-Trace-Id"}
    if trace is not None:
        headers["X-Trace-Id"] = trace
    api.runtime.identity.workspace.side_effect = BillingError(40303, "Workspace membership is required.")
    response = api.client.get(BASE + "/overview", headers=headers)
    generated = response.headers["X-Trace-Id"]
    assert str(UUID(generated)) == generated
    assert response.json()["traceId"] == generated


def test_nonmember_overview_denial_does_not_read_balances(api):
    api.runtime.identity.workspace.side_effect = BillingError(40303, "Workspace membership is required.")
    response = api.client.get(BASE + "/overview", headers=HEADERS)
    assert response.status_code == 403
    assert response.json() == {
        "code": 40303,
        "message": "Workspace membership is required.",
        "data": None,
        "traceId": "trace-api-contract",
    }
    api.runtime.balances.overview.assert_not_awaited()


@pytest.mark.parametrize("endpoint", ["/members", "/member-caps/default", f"/member-caps/{TARGET}"])
def test_admin_permission_failure_short_circuits_queries_and_writes(api, endpoint):
    api.runtime.identity.admin.side_effect = BillingError(
        40302, "Workspace administrator access is required."
    )
    if endpoint == "/members":
        response = api.client.get(BASE + endpoint, headers=HEADERS)
    else:
        response = api.client.put(BASE + endpoint, headers=HEADERS, json={"cap": 1000})
    assert response.status_code == 403
    assert response.json()["code"] == 40302
    api.runtime.identity.member.assert_not_awaited()
    api.runtime.balances.members.assert_not_awaited()
    api.runtime.balances.set_cap.assert_not_awaited()


def test_admin_cannot_limit_workspace_owner(api):
    api.runtime.identity.member.return_value = {"userId": str(OWNER), "role": "OWNER"}
    response = api.client.put(BASE + f"/member-caps/{OWNER}", headers=HEADERS, json={"cap": 10})
    assert response.status_code == 403
    assert response.json()["code"] == 40304
    api.runtime.balances.set_cap.assert_not_awaited()


@pytest.mark.parametrize("cap", [0, 10, None])
def test_admin_cannot_update_another_owner_with_different_creator_id(api, cap):
    api.runtime.identity.member.return_value = {"userId": str(TARGET), "role": "OWNER"}
    assert TARGET != api.runtime.identity.admin.return_value.owner_id
    response = api.client.put(BASE + f"/member-caps/{TARGET}", headers=HEADERS, json={"cap": cap})
    assert response.status_code == 403
    assert response.json()["code"] == 40304
    api.runtime.balances.set_cap.assert_not_awaited()


def test_owner_can_update_owner_cap(api):
    api.runtime.identity.admin.return_value = WorkspaceAccess(OWNER, "OWNER")
    response = api.client.put(BASE + f"/member-caps/{OWNER}", headers=HEADERS, json={"cap": 10})
    assert response.status_code == 200
    api.runtime.balances.set_cap.assert_awaited_once_with(WORKSPACE, OWNER, 10)


def test_admin_can_update_original_creator_who_is_now_regular_member(api):
    api.runtime.identity.member.return_value = {"userId": str(OWNER), "role": "MEMBER"}
    response = api.client.put(BASE + f"/member-caps/{OWNER}", headers=HEADERS, json={"cap": 10})
    assert response.status_code == 200
    api.runtime.balances.set_cap.assert_awaited_once_with(WORKSPACE, OWNER, 10)


def test_target_must_be_member_before_cap_write(api):
    api.runtime.identity.member.side_effect = BillingError(40303, "Workspace membership is required.")
    response = api.client.put(BASE + f"/member-caps/{TARGET}", headers=HEADERS, json={"cap": 10})
    assert response.status_code == 403
    assert response.json()["code"] == 40303
    api.runtime.balances.set_cap.assert_not_awaited()


@pytest.mark.parametrize("cap", [None, 0, 200000])
def test_default_route_does_not_get_parsed_as_user_uuid(api, cap):
    api.runtime.balances.set_cap.return_value = {"cap": cap}
    response = api.client.put(BASE + "/member-caps/default", headers=HEADERS, json={"cap": cap})
    assert response.status_code == 200
    assert response.json() == {"cap": cap}
    api.runtime.balances.set_cap.assert_awaited_once_with(WORKSPACE, None, cap)
    api.runtime.identity.member.assert_not_awaited()


def test_null_member_cap_reaches_service_as_removal(api):
    api.runtime.balances.set_cap.return_value = {"userId": str(TARGET), "cap": 1000, "capSource": "DEFAULT"}
    response = api.client.put(BASE + f"/member-caps/{TARGET}", headers=HEADERS, json={"cap": None})
    assert response.status_code == 200
    assert response.json()["capSource"] == "DEFAULT"
    api.runtime.balances.set_cap.assert_awaited_once_with(WORKSPACE, TARGET, None)


@pytest.mark.parametrize(
    "body",
    [{}, {"cap": "1000"}, {"cap": True}, {"cap": False}, {"cap": 1.0}, {"cap": -1},
     {"cap": 9223372036854775808}, {"cap": 1000, "unknown": "private-value"}],
)
@pytest.mark.parametrize("endpoint", ["default", str(TARGET)])
def test_strict_cap_validation_returns_400_instead_of_422(api, body, endpoint):
    response = api.client.put(BASE + f"/member-caps/{endpoint}", headers=HEADERS, json=body)
    assert response.status_code == 400
    data = response.json()
    assert data["code"] == 40001
    assert data["traceId"] == HEADERS["X-Trace-Id"]
    assert data["data"]["fields"]
    assert all(set(item) == {"path", "problem"} for item in data["data"]["fields"])
    assert "private-value" not in response.text
    api.runtime.balances.set_cap.assert_not_awaited()


@pytest.mark.parametrize("content", ["", "{invalid-json"])
def test_missing_or_invalid_json_body_returns_400(api, content):
    response = api.client.put(BASE + "/member-caps/default", headers=HEADERS, content=content)
    assert response.status_code == 400
    assert response.json()["code"] == 40001
    api.runtime.balances.set_cap.assert_not_awaited()


def test_invalid_path_uuid_returns_400(api):
    response = api.client.get("/api/v1/billing/workspaces/not-a-uuid/overview", headers=HEADERS)
    assert response.status_code == 400
    assert response.json()["code"] == 40001
    api.runtime.balances.overview.assert_not_awaited()


@pytest.mark.parametrize("database_ok,redis_ok", [(True, True), (False, True), (True, False), (False, False)])
def test_health_probes_both_dependencies_and_reports_failures(api, database_ok, redis_ok):
    if not database_ok:
        api.connection.execute.side_effect = SQLAlchemyError("postgres://private-password")
    if not redis_ok:
        api.runtime.redis.ping.side_effect = RedisConnectionError("redis://private-password")
    response = api.client.get("/health")
    assert response.status_code == (200 if database_ok and redis_ok else 503)
    assert response.json() == {
        "status": "ok" if database_ok and redis_ok else "unhealthy",
        "checks": {"database": database_ok, "redis": redis_ok},
    }
    assert str(api.connection.execute.call_args.args[0]) == "SELECT 1"
    api.runtime.redis.ping.assert_awaited_once()
    assert "private-password" not in response.text


def test_health_handles_connection_acquisition_failure(api):
    api.db_context.__aenter__.side_effect = SQLAlchemyError("postgres://private-password")
    response = api.client.get("/health")
    assert response.status_code == 503
    assert response.json()["checks"] == {"database": False, "redis": True}
    api.connection.execute.assert_not_awaited()
    api.runtime.redis.ping.assert_awaited_once()


@pytest.mark.parametrize(
    "error", [RedisConnectionError("private-password"), SQLAlchemyError("private-query")]
)
def test_storage_errors_return_sanitized_contract(api, error):
    api.runtime.balances.overview.side_effect = error
    response = api.client.get(BASE + "/overview", headers=HEADERS)
    assert response.status_code == 503
    assert response.json() == {
        "code": 50301,
        "message": "Billing storage is unavailable.",
        "data": None,
        "traceId": "trace-api-contract",
    }
    assert "private" not in response.text


def test_internal_reload_returns_new_version(api):
    response = api.client.post("/internal/v1/admin/policy/reload", headers={"X-Trace-Id": "reload-trace"})
    assert response.status_code == 200
    assert response.json() == {"version": "2026-11-03.2"}
    assert response.headers["X-Trace-Id"] == "reload-trace"
    api.runtime.policies.reload.assert_awaited_once()


def test_internal_reload_rejection_returns_sanitized_validation_contract(api):
    error = PolicyLoadError([{"path": "plans", "problem": "greater_than_equal"}])
    error.__cause__ = RuntimeError("private-password")
    api.runtime.policies.reload.side_effect = error
    response = api.client.post("/internal/v1/admin/policy/reload", headers={"X-Trace-Id": "reload-trace"})
    assert response.status_code == 400
    assert response.json()["code"] == 40001
    assert response.json()["traceId"] == "reload-trace"
    assert response.json()["data"]["fields"]
    assert "private-password" not in response.text


@pytest.mark.parametrize("body", [{}, {"planName": ""}, {"planName": True}, {"planName": "pro", "extra": 1}])
def test_internal_subscription_update_rejects_invalid_contract(api, body):
    response = api.client.put(f"/internal/v1/admin/subscriptions/{WORKSPACE}", json=body)
    assert response.status_code == 400
    assert response.json()["code"] == 40001
    api.runtime.subscriptions.change_plan.assert_not_awaited()


def test_debug_events_requires_filter_and_passes_snake_case_query(api):
    response = api.client.get("/internal/v1/debug/events")
    assert response.status_code == 400
    api.runtime.event_repository.query.assert_not_awaited()
    request_id = UUID("a23fd910-9935-4c12-ab3e-f1b773d71754")
    response = api.client.get("/internal/v1/debug/events", params={"request_id": str(request_id)})
    assert response.status_code == 200
    assert response.json() == {"items": []}
    api.runtime.event_repository.query.assert_awaited_once_with(request_id, None)
