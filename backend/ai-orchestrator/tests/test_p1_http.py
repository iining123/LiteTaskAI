import asyncio
from types import SimpleNamespace
from uuid import uuid4

import httpx
import pytest
from fastapi import FastAPI

from ai_orchestrator.api.errors import install_error_handlers
from ai_orchestrator.api.requests import router
from ai_orchestrator.contracts.sse_events import AgentCompleted, AgentStarted
from ai_orchestrator.core.tasks import TaskSupervisor
from ai_orchestrator.identity.gateway_headers import GatewayHeadersIdentity
from ai_orchestrator.orchestration.synthesis import Synthesizer
from ai_orchestrator.streaming.publisher import EventPublisher

from .test_p1_orchestration import MemoryRedis
from .test_p1_orchestration import setup as setup_fixture

setup = setup_fixture


class StreamRedis(MemoryRedis):
    def __init__(self):
        super().__init__()
        self.streams = {}

    async def xadd(self, key, data, **kw):
        entries = self.streams.setdefault(key, [])
        stream_id = f"{len(entries) + 100}-0"
        entries.append((stream_id, {k: str(v) for k, v in data.items()}))
        self.values[key] = True
        return stream_id

    async def xread(self, streams, **kw):
        key, cursor = next(iter(streams.items()))
        for _ in range(1000):
            entries = [
                (sid, data)
                for sid, data in self.streams.get(key, [])
                if int(sid.split("-")[0]) > int(cursor.split("-")[0])
            ]
            if entries:
                return [(key, entries)]
            await asyncio.sleep(0.001)
        raise AssertionError("SSE did not receive a terminal event")


@pytest.fixture
def http_app(request):
    s = request.getfixturevalue("setup")
    redis = StreamRedis()
    publisher = EventPublisher(redis)
    s.o._redis, s.o._events = redis, publisher
    old_run = s.o._agents.run.side_effect

    async def agent(task):
        await publisher.publish(
            AgentStarted(
                request_id=task.request_id,
                agent_run_id=task.agent_run_id,
                agent_id=task.agent_id,
                title="Progress analysis",
            )
        )
        result = await old_run(task)
        await publisher.publish(
            AgentCompleted(
                request_id=task.request_id,
                agent_run_id=task.agent_run_id,
                status=result.status,
                latency_ms=1,
                tokens=result.usage.tokens,
                output=result.output,
            )
        )
        return result

    async def stream(*args):
        yield "Test answer"

    s.o._agents.run.side_effect = agent
    s.o._synthesizer = Synthesizer(SimpleNamespace(stream=stream), "Synthesize", publisher)
    tasks = TaskSupervisor()
    app = FastAPI()
    install_error_handlers(app)
    app.include_router(router)
    app.state.container = SimpleNamespace(
        orchestrator=s.o, redis=redis, tasks=tasks, identity=GatewayHeadersIdentity()
    )
    return s, app, tasks


async def test_http_post_sse_camelcase_and_duplicate_replay(http_app):
    s, app, tasks = http_app
    headers = {"X-Auth-Source": "gateway", "X-User-Id": str(s.user.user_id), "X-Trace-Id": "http-test"}
    payload = {
        "clientRequestId": str(uuid4()),
        "projectId": str(uuid4()),
        "message": "Summarize",
        "agentId": "progress",
    }
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
        first = await client.post("/api/v1/ai/requests", headers=headers, json=payload)
        assert first.status_code == 200 and first.headers["content-type"].startswith("text/event-stream")
        names = [
            line.removeprefix("event: ") for line in first.text.splitlines() if line.startswith("event:")
        ]
        assert names == ["meta", "agent.started", "agent.completed", "synthesis.started", "answer", "done"]
        assert '"requestId"' in first.text and '"agentRunId"' in first.text
        assert '"request_id"' not in first.text
        replay = await client.post("/api/v1/ai/requests", headers=headers, json=payload)
        assert replay.text == first.text
        assert s.o._agents.run.await_count == 1
    await tasks.shutdown()


async def test_http_errors_before_stream_are_json(http_app):
    s, app, tasks = http_app
    payload = {
        "clientRequestId": str(uuid4()),
        "projectId": str(uuid4()),
        "message": "Summarize",
        "agentId": "invalid",
    }
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app), base_url="http://test") as client:
        no_auth = await client.post("/api/v1/ai/requests", json=payload)
        assert no_auth.status_code == 401 and no_auth.json()["code"] == 40101
        invalid = await client.post(
            "/api/v1/ai/requests",
            json=payload,
            headers={"X-Auth-Source": "gateway", "X-User-Id": str(s.user.user_id)},
        )
        assert invalid.status_code == 400
        assert set(invalid.json()) == {"code", "message", "data", "traceId"}
    await tasks.shutdown()
