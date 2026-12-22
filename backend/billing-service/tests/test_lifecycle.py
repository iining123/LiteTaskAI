from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from billing_service.container import Container


@pytest.mark.parametrize("failing", ["policy", "events", "http", "redis"])
async def test_cleanup_continues_after_a_resource_fails(failing):
    operations = {name: AsyncMock() for name in ("policy", "events", "http", "redis", "engine")}
    operations[failing].side_effect = RuntimeError("private")
    container = Container(
        engine=SimpleNamespace(dispose=operations["engine"]),
        redis=SimpleNamespace(aclose=operations["redis"]),
        http=SimpleNamespace(aclose=operations["http"]),
        policies=SimpleNamespace(close=operations["policy"]),
        subscriptions=None,
        balances=None,
        identity=None,
        events=SimpleNamespace(close=operations["events"]),
        event_repository=None,
    )
    await container.close()
    for operation in operations.values():
        operation.assert_awaited_once()
