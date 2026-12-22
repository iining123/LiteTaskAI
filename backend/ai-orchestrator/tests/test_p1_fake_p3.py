import asyncio
from datetime import UTC, datetime
from types import SimpleNamespace
from uuid import uuid4

import httpx
import pytest

from ai_orchestrator.persistence import redis_keys

from .test_p1_http import http_app
from .test_p1_orchestration import MemoryRequests, setup


class FakeP3:
    def __init__(self):
        self.requests = FakeRequests(self)
        self.conversations = self
        self.usage = self
        self.messages = []
        self.ledger = []

    async def add_message(self, **fields):
        row = SimpleNamespace(id=uuid4(), created_at=datetime.now(UTC), **fields)
        self.messages.append(row)
        return row

    async def recent_messages(self, conversation_id, limit=50):
        return [m for m in self.messages if m.conversation_id == conversation_id][-limit:]

    async def list_for_request(self, request_id):
        return [r for r in self.ledger if r.request_id == request_id]


class FakeRequests(MemoryRequests):
    def __init__(self, store):
        super().__init__()
        self.store = store
        self.lock = asyncio.Lock()

    async def admit(self, **fields):
        async with self.lock:
            result = await super().admit(**fields)
            if result.created:
                await self.store.add_message(
                    conversation_id=result.request.conversation_id,
                    workspace_id=fields["workspace_id"],
                    role="USER",
                    content=fields["message"],
                    tokens=fields["message_tokens"],
                    request_id=result.request.id,
                )
            return result


@pytest.mark.parametrize("agent_fails", [False, True])
async def test_fake_p3_http_storage_replay_and_cleanup(http_app, agent_fails, tmp_path):
    s, app, tasks = http_app
    store = FakeP3()
    s.o._repos = store
    agent = s.o._agents.run.side_effect

    async def recorded_agent(task):
        store.ledger.append(SimpleNamespace(
            request_id=task.request_id, kind="MODEL", input_cache_hit_tokens=0,
            input_cache_miss_tokens=12, output_tokens=8, reasoning_tokens=0,
        ))
        if agent_fails:
            raise RuntimeError("Injected agent failure")
        return await agent(task)

    s.o._agents.run.side_effect = recorded_agent
    payload = {
        "clientRequestId": str(uuid4()), "projectId": str(uuid4()),
        "message": "Check progress", "agentId": "progress",
    }
    headers = {"X-Auth-Source": "gateway", "X-User-Id": str(s.user.user_id)}
    try:
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
            response = await client.post("/api/v1/ai/requests", json=payload, headers=headers)
            assert response.status_code == 200
            row = next(iter(store.requests.rows.values()))
            assert row.state == ("FAILED" if agent_fails else "COMPLETED")
            assert [m.role for m in store.messages] == (["USER"] if agent_fails else ["USER", "ASSISTANT"])
            assert s.o._redis.values[redis_keys.user_running(s.user.user_id)] == 0
            assert f"event: {'error' if agent_fails else 'done'}" in response.text
            if not agent_fails:
                assert row.result["answer"] == store.messages[-1].content == "Test answer"
                assert row.result["tokens"]["inputCacheMiss"] == 12
                assert row.result["tokens"]["output"] == 8
            replay = await client.post("/api/v1/ai/requests", json=payload, headers=headers)
            assert replay.text == response.text
            assert len(store.requests.rows) == 1
            assert len(store.ledger) == 1
            assert store.requests.claims == 1
            (tmp_path / "response.sse").write_text(response.text, encoding="utf-8")
    finally:
        await tasks.shutdown()
