import asyncio
import os
import time
from contextlib import asynccontextmanager
from urllib.parse import urlparse
from uuid import UUID, uuid4

import asyncpg
import httpx
from redis.asyncio import Redis


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


@asynccontextmanager
async def preserve_workspace(workspace_id):
    database_url = os.environ["BILLING_SMOKE_DATABASE_URL"]
    redis_url = os.environ["BILLING_SMOKE_REDIS_URL"]
    require(os.environ.get("BILLING_SMOKE_ALLOW_WRITES") == "1", "Enable dedicated test writes explicitly.")
    require(urlparse(database_url).path == "/billing_test", "Use the dedicated billing_test database.")
    require(urlparse(redis_url).port == 16385, "Use the dedicated test Redis port 16385.")
    connection = await asyncpg.connect(database_url)
    redis = Redis.from_url(redis_url)
    pattern = f"billing:{{{workspace_id}}}:*"
    rows = {}
    cached = {}
    started = time.monotonic()
    try:
        for table in ("subscriptions", "member_caps"):
            rows[table] = await connection.fetch(
                f"SELECT * FROM {table} WHERE workspace_id = $1", workspace_id
            )
        async for key in redis.scan_iter(match=pattern):
            require(not key.endswith(b":config-sync"), "Workspace settings are currently being changed.")
            cached[key] = (await redis.dump(key), await redis.pttl(key))
        try:
            yield
        finally:
            lock = redis.lock(f"billing:{{{workspace_id}}}:config-sync", timeout=30, blocking_timeout=10)
            async with lock:
                async with connection.transaction():
                    for table in ("member_caps", "subscriptions"):
                        await connection.execute(f"DELETE FROM {table} WHERE workspace_id = $1", workspace_id)
                    for table, records in rows.items():
                        for record in records:
                            columns = ", ".join(record.keys())
                            placeholders = ", ".join(f"${index + 1}" for index in range(len(record)))
                            await connection.execute(
                                f"INSERT INTO {table} ({columns}) VALUES ({placeholders})", *record.values()
                            )
                async for key in redis.scan_iter(match=pattern):
                    if not key.endswith(b":config-sync"):
                        await redis.delete(key)
                elapsed = int((time.monotonic() - started) * 1000)
                for key, (dump, ttl) in cached.items():
                    if dump is not None and (ttl == -1 or ttl > elapsed):
                        await redis.restore(key, 0 if ttl == -1 else ttl - elapsed, dump, replace=True)
            print("PASS: dedicated workspace subscription, caps, and cache restored")
    finally:
        await redis.aclose()
        await connection.close()


async def run():
    user_id = UUID(os.environ["USER_ID"])
    workspace_id = UUID(os.environ["WORKSPACE_ID"])
    base_url = os.environ.get("BILLING_SMOKE_URL", "http://127.0.0.1:18085")
    require(urlparse(base_url).hostname in {"127.0.0.1", "localhost"}, "Use the local test service.")
    trace_id = f"billing-smoke-{uuid4()}"
    headers = {"X-Auth-Source": "gateway", "X-User-Id": str(user_id), "X-Trace-Id": trace_id}
    public = f"/api/v1/billing/workspaces/{workspace_id}"
    async with httpx.AsyncClient(base_url=base_url, headers=headers, timeout=15) as client:
        async def call(method, path, expected=200, **kwargs):
            response = await client.request(method, path, **kwargs)
            require(response.status_code == expected, f"{method} {path}: HTTP {response.status_code}")
            require(response.headers.get("X-Trace-Id") == trace_id, "Trace header did not round-trip.")
            return response.json()

        health = await call("GET", "/health")
        require(health == {"status": "ok", "checks": {"database": True, "redis": True}}, "Unhealthy service.")
        print("PASS: real database and Redis health")
        async with preserve_workspace(workspace_id):
            overview = await call("GET", public + "/overview")
            require(overview["unit"] == "token", "Unexpected billing unit.")
            require("code" not in overview and "data" not in overview, "Unexpected response wrapper.")
            require(
                set(overview["workspace"]) == {"limit", "used", "held", "available"},
                "Unexpected workspace balance fields.",
            )
            members = await call("GET", public + "/members")
            require(isinstance(members["items"], list), "Invalid members response.")
            print("PASS: real core authorization, overview, and members")
            default = await call("PUT", public + "/member-caps/default", json={"cap": 5000})
            require(default == {"cap": 5000}, "Default cap was not stored.")
            member = await call("PUT", public + f"/member-caps/{user_id}", json={"cap": 3000})
            require(member["cap"] == 3000 and member["capSource"] == "MEMBER", "Member cap was not stored.")
            overview = await call("GET", public + "/overview")
            require(overview["me"]["cap"] == 3000, "Member cap readback failed.")
            member = await call("PUT", public + f"/member-caps/{user_id}", json={"cap": None})
            require(member["cap"] == 5000 and member["capSource"] == "DEFAULT", "Cap fallback failed.")
            await call("PUT", public + "/member-caps/default", json={"cap": None})
            overview = await call("GET", public + "/overview")
            require(overview["me"]["cap"] is None, "Unlimited cap readback failed.")
            print("PASS: default and member caps, null removal, and fallback")
            for payload in ({"cap": True}, {"cap": "100"}, {"cap": -1}, {}, {"cap": 0, "extra": 1}):
                failure = await call("PUT", public + "/member-caps/default", expected=400, json=payload)
                require(failure["code"] == 40001, "Invalid cap did not return 40001.")
            print("PASS: strict input validation returns HTTP 400 / 40001")
            stranger = {"X-User-Id": str(uuid4())}
            failure = await call("GET", public + "/overview", expected=403, headers=stranger)
            require(failure["code"] == 40303, "Nonmember rejection did not return 40303.")
            print("PASS: real core rejects a nonmember")
            subscription_path = f"/internal/v1/admin/subscriptions/{workspace_id}"
            upgrade = await call("PUT", subscription_path, json={"planName": "pro"})
            require(upgrade["planName"] == "pro", "Upgrade did not apply immediately.")
            overview = await call("GET", public + "/overview")
            require(overview["workspace"]["limit"] == 2000000, "Upgraded quota is incorrect.")
            downgrade = await call("PUT", subscription_path, json={"planName": "free"})
            require(
                downgrade["planName"] == "pro"
                and downgrade["pendingPlanName"] == "free"
                and downgrade["pendingEffectiveAt"] is not None,
                "Downgrade was not scheduled for the next period.",
            )
            overview = await call("GET", public + "/overview")
            require(overview["workspace"]["limit"] == 2000000, "Scheduled downgrade changed current quota.")
            print("PASS: immediate plan upgrade and deferred downgrade")
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                events = await call("GET", "/internal/v1/debug/events", params={"trace_id": trace_id})
                if any(
                    item["point"] == "billing.permission_check" and item["outcome"] == "DENY"
                    for item in events["items"]
                ):
                    break
                await asyncio.sleep(0.2)
            else:
                raise RuntimeError("B10 permission event was not persisted within 10 seconds.")
            print("PASS: trace propagation and persisted B10 permission event")
    print("PASS: P1 Docker API smoke complete; core data was read only")


if __name__ == "__main__":
    try:
        asyncio.run(run())
    except (KeyError, ValueError, RuntimeError) as error:
        raise SystemExit(str(error)) from None
