from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from billing_service.main import create_app


@pytest.mark.parametrize("payload", [b"\xff", b"{broken", b"\x00"])
def test_invalid_json_uses_validation_contract(payload):
    container = SimpleNamespace()
    with TestClient(create_app(container)) as client:
        response = client.put(
            f"/api/v1/billing/workspaces/{uuid4()}/member-caps/default",
            content=payload,
            headers={"Content-Type": "application/json", "X-Trace-Id": "invalid-body"},
        )
    assert response.status_code == 400
    assert response.json()["code"] == 40001
    assert response.json()["data"]["fields"]
    assert response.json()["traceId"] == response.headers["X-Trace-Id"] == "invalid-body"


def test_unexpected_dependency_failure_has_safe_envelope_and_trace():
    container = SimpleNamespace(
        identity=SimpleNamespace(workspace=AsyncMock(side_effect=ValueError("secret")))
    )
    with TestClient(create_app(container)) as client:
        response = client.get(
            f"/api/v1/billing/workspaces/{uuid4()}/overview",
            headers={"X-Auth-Source": "gateway", "X-User-Id": str(uuid4()), "X-Trace-Id": "safe-trace"},
        )
    assert response.status_code == 500
    assert response.json()["code"] == 50001
    assert response.json()["data"] is None
    assert response.json()["traceId"] == response.headers["X-Trace-Id"] == "safe-trace"
    assert "secret" not in response.text
