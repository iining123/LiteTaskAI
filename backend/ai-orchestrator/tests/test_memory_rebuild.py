"""Audit M04: a rebuild replaces the stored notes only when it fully succeeded; otherwise they stay as they were."""

from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any
from uuid import uuid4

import pytest

from ai_orchestrator.context import rebuild
from ai_orchestrator.context.summary import ERROR, SKIPPED_BUSY, SKIPPED_NOTHING, UPDATED, FoldResult
from ai_orchestrator.persistence.repositories.memories import Cursor, MemoryRow

OLD = {"schemaVersion": 1, "generalRequirements": ["Keep answers short"], "topics": []}
NEW = {"schemaVersion": 1, "generalRequirements": [], "topics": []}
SCOPE = object()


@dataclass(frozen=True)
class Deps:
    memories: Any


def stored(version=3):
    """The real notes, with the same version check as the database (CandidateMemories has it)."""
    memories = rebuild.CandidateMemories()
    memories.row = MemoryRow(OLD, 10, Cursor(datetime(2026, 11, 1, tzinfo=UTC), uuid4()), version, 0)
    return memories


def fake_strategy(monkeypatch, outcomes, during=None):
    """A fold that saves to whatever repository it was given once per UPDATED batch, then reports outcomes."""

    class Strategy:
        def __init__(self, deps):
            self._deps = deps

        async def fold(self, scope, budget):
            memories = self._deps.memories
            assert await memories.get(scope) is None  # the rebuild starts from no notes, not the stored ones
            results = []
            for outcome in outcomes:
                if outcome == UPDATED:
                    row = await memories.get(scope)
                    version = row.version if row else None
                    cursor = Cursor(datetime.now(UTC), uuid4())
                    assert await memories.save(scope, NEW, notes_tokens=5, cursor=cursor, expected_version=version)
                results.append(FoldResult(outcome))
            if during:
                await during()
            return results

    monkeypatch.setattr(rebuild, "SummaryStrategy", Strategy)
    return Strategy(Deps(memories=None))


async def test_a_successful_rebuild_replaces_the_notes_in_one_write(monkeypatch):
    memories = stored()
    strategy = fake_strategy(monkeypatch, [UPDATED, UPDATED])
    assert await rebuild.rebuild_notes(strategy, memories, SCOPE, 1000) == rebuild.REPLACED
    assert memories.row.notes == NEW and memories.row.version == 4


@pytest.mark.parametrize("outcomes", [[UPDATED, ERROR], [SKIPPED_BUSY], [SKIPPED_NOTHING], []])
async def test_a_failed_or_skipped_rebuild_keeps_the_old_notes(monkeypatch, outcomes):
    memories = stored()
    strategy = fake_strategy(monkeypatch, outcomes)
    assert await rebuild.rebuild_notes(strategy, memories, SCOPE, 1000) == rebuild.KEPT_OLD
    assert memories.row.notes == OLD and memories.row.version == 3


async def test_notes_saved_by_a_turn_during_the_rebuild_are_not_overwritten(monkeypatch):
    memories = stored()

    async def a_turn_folds_meanwhile():
        row = memories.row
        await memories.save(SCOPE, OLD, notes_tokens=11, cursor=row.cursor, expected_version=row.version)

    strategy = fake_strategy(monkeypatch, [UPDATED], during=a_turn_folds_meanwhile)
    assert await rebuild.rebuild_notes(strategy, memories, SCOPE, 1000) == rebuild.CONFLICT
    assert memories.row.notes == OLD and memories.row.version == 4 and memories.row.notes_tokens == 11
