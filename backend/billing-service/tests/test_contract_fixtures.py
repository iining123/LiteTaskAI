import json
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from test_balances import balances as balances

from billing_service import redis_keys
from billing_service.errors import BillingError
from billing_service.main import create_app

FIXTURES = Path(__file__).resolve().parents[2] / "contracts" / "fixtures"


def shape(value):
    if isinstance(value, dict):
        if "capSource" in value:
            assert value["capSource"] in {None, "MEMBER", "DEFAULT"}
        return {key: shape(item) for key, item in value.items()}
    if isinstance(value, list):
        return sorted({repr(shape(item)) for item in value})
    return type(value).__name__


def example(path):
    return json.loads((FIXTURES / path).read_text(encoding="utf-8"))


def client_for(state, member=False):
    identity = SimpleNamespace(workspace=AsyncMock(), admin=AsyncMock(), member=AsyncMock())
    if member:
        identity.admin.side_effect = BillingError(40302, "Workspace administrator access is required.")
    runtime = SimpleNamespace(balances=state.service, identity=identity)
    return httpx.AsyncClient(
        transport=httpx.ASGITransport(app=create_app(runtime)),
        base_url="http://billing",
        headers={"X-Auth-Source": "gateway", "X-User-Id": str(state.user_id)},
    )


@pytest.mark.parametrize("scenario", ["member", "admin", "overdrawn", "unlimited", "empty"])
async def test_real_overview_output_matches_shared_example(balances, scenario):
    state = balances
    if scenario != "empty":
        await state.redis.hset(
            redis_keys.quota(state.workspace_id, state.period_key),
            mapping={
                "limit": 200000,
                "used": 201000 if scenario == "overdrawn" else 100,
                "held": 10,
            },
        )
        await state.redis.hset(
            redis_keys.member(state.workspace_id, state.user_id, state.period_key),
            mapping={"used": 50, "held": 0},
        )
    if scenario not in {"empty", "unlimited"}:
        await state.caps.set(state.workspace_id, state.user_id, 1000)
    async with client_for(state, member=scenario == "member") as client:
        result = await client.get(f"/api/v1/billing/workspaces/{state.workspace_id}/overview")
    assert result.status_code == 200
    body = result.json()
    assert shape(body) == shape(example(f"billing_overview/{scenario}.json"))
    assert body["unit"] == "token"
    if scenario == "empty":
        assert body["workspace"]["used"] == 0
        assert await state.redis.dbsize() == 0
    if scenario == "overdrawn":
        assert body["workspace"]["available"] < 0


async def test_real_members_and_cap_outputs_match_shared_examples(balances):
    state = balances
    await state.redis.hset(
        redis_keys.member(state.workspace_id, state.user_id, state.period_key),
        mapping={"used": 100, "held": 0},
    )
    base = f"/api/v1/billing/workspaces/{state.workspace_id}"
    async with client_for(state) as client:
        result = await client.put(base + f"/member-caps/{state.user_id}", json={"cap": 200000})
        assert result.status_code == 200
        assert shape(result.json()) == shape(example("billing_member_caps/response.json"))
        result = await client.get(base + "/members")
        assert result.status_code == 200
        assert shape(result.json()) == shape(example("billing_members/response.json"))
        result = await client.put(base + "/member-caps/default", json={"cap": 1000})
        assert result.status_code == 200
        assert shape(result.json()) == shape(example("billing_default_cap/response.json"))


@pytest.mark.parametrize("endpoint", ["members", "member-caps/default", "member-caps/self"])
async def test_member_admin_routes_return_40302(balances, endpoint):
    endpoint = endpoint.replace("self", str(balances.user_id))
    path = f"/api/v1/billing/workspaces/{balances.workspace_id}/{endpoint}"
    async with client_for(balances, member=True) as client:
        result = await client.get(path) if endpoint == "members" else await client.put(path, json={"cap": 1})
    assert result.status_code == 403
    assert result.json()["code"] == 40302
