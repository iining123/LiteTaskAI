from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

from ai_orchestrator.api.requests import create_request
from ai_orchestrator.contracts.api import CreateAiRequest
from ai_orchestrator.identity.base import UserContext


async def test_duplicate_before_meta_does_not_spawn_early():
    rid = uuid4()
    container = SimpleNamespace(
        orchestrator=SimpleNamespace(accept=AsyncMock(return_value=rid), run=AsyncMock()),
        redis=SimpleNamespace(exists=AsyncMock(return_value=False)),
        tasks=SimpleNamespace(spawn=Mock()),
    )
    response = await create_request(
        CreateAiRequest(client_request_id=uuid4(), project_id=uuid4(), message="hello"),
        UserContext(uuid4(), None, "trace"),
        container,
    )
    container.tasks.spawn.assert_not_called()
    container.orchestrator.run.assert_not_called()
    assert response.media_type == "text/event-stream"
