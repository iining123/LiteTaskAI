"""执行外壳回归。准入事务与 HTTP 全链路测试由 P1/P3 实现时补齐。"""
import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from ai_orchestrator.orchestration.orchestrator import Orchestrator


def make_orchestrator(claim):
    instance = object.__new__(Orchestrator)
    instance._repos = SimpleNamespace(requests=SimpleNamespace(claim_for_run=claim))
    instance._run_admitted = AsyncMock()
    instance._events = AsyncMock()
    instance._redis = AsyncMock()
    return instance


@pytest.mark.asyncio
async def test_loser_neither_runs_nor_releases_winners_resources():
    instance = make_orchestrator(AsyncMock(return_value=False))
    await instance.run(uuid4())
    instance._run_admitted.assert_not_awaited()
    instance._events.close.assert_not_awaited()
    instance._redis.decr.assert_not_awaited()


@pytest.mark.asyncio
async def test_winner_delegates_once_with_same_request_id():
    request_id = uuid4()
    instance = make_orchestrator(AsyncMock(return_value=True))
    await instance.run(request_id)
    instance._run_admitted.assert_awaited_once_with(request_id)


@pytest.mark.asyncio
async def test_competing_invocations_only_delegate_winner():
    instance = make_orchestrator(AsyncMock(side_effect=[True, False, False]))
    request_id = uuid4()
    await asyncio.gather(*(instance.run(request_id) for _ in range(3)))
    instance._run_admitted.assert_awaited_once_with(request_id)


@pytest.mark.asyncio
async def test_database_failure_never_falls_back_to_unlocked_execution():
    instance = make_orchestrator(AsyncMock(side_effect=RuntimeError("database unavailable")))
    with pytest.raises(RuntimeError, match="database unavailable"):
        await instance.run(uuid4())
    instance._run_admitted.assert_not_awaited()
    instance._events.close.assert_not_awaited()
    instance._redis.decr.assert_not_awaited()
