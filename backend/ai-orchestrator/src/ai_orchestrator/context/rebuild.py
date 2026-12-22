"""Rebuild one conversation's notes from its messages (memory spec 8.4 and 13.1 item 8; internal tool).

    python -m ai_orchestrator.context.rebuild <conversationId> [--dry-run]

Inside the container: docker compose exec ai-orchestrator python -m ai_orchestrator.context.rebuild <id>

The same fold as after_turn runs from no notes with the smallest history_tokens of budget.yaml, so the
result matches normal operation: the oldest turns go into the notes until the whiteboard is under
fold_target, the latest turns stay raw. Model usage is attributed to the conversation's latest request
and marked billable=false, like every memory update.

The fold writes to an in-memory candidate, never to the stored notes. Only when every batch succeeded
does the candidate replace them, in one write conditioned on the version read before the rebuild; a
failed, skipped or raced rebuild leaves the stored notes exactly as they were (audit M04).
"""

import argparse
import asyncio
import logging
from dataclasses import replace
from datetime import UTC, datetime
from typing import Any, cast
from uuid import UUID

from sqlalchemy import select

from ai_orchestrator.context.base import MemoryScope
from ai_orchestrator.context.summary import UPDATED, SummaryStrategy
from ai_orchestrator.persistence.models import AiRequest
from ai_orchestrator.persistence.repositories.memories import Cursor, MemoriesRepository, MemoryRow

REPLACED, KEPT_OLD, CONFLICT = 0, 1, 2  # exit codes


class CandidateMemories:
    """The notes repository the fold sees during a rebuild: one conversation, in memory, starting empty."""

    def __init__(self) -> None:
        self.row: MemoryRow | None = None

    async def get(self, scope: Any) -> MemoryRow | None:
        return self.row

    async def save(
        self, scope: Any, notes: dict[str, Any], *, notes_tokens: int, cursor: Cursor, expected_version: int | None,
    ) -> bool:
        if expected_version != (self.row.version if self.row else None):
            return False
        self.row = MemoryRow(notes, notes_tokens, cursor, (expected_version or 0) + 1, 0, datetime.now(UTC))
        return True

    async def save_requirements(
        self, scope: Any, notes: dict[str, Any], *, notes_tokens: int, expected_version: int | None,
    ) -> bool:
        row = self.row
        if expected_version != (row.version if row else None):
            return False
        self.row = MemoryRow(notes, notes_tokens, row.cursor if row else None, (expected_version or 0) + 1,
                             row.failure_count if row else 0, datetime.now(UTC))
        return True

    async def record_failure(self, scope: Any, error: str) -> int:
        row = self.row or MemoryRow(None, 0, None, 0, 0)
        self.row = replace(row, failure_count=row.failure_count + 1, updated_at=datetime.now(UTC))
        return self.row.failure_count


async def rebuild_notes(strategy: SummaryStrategy, memories: Any, scope: MemoryScope, budget: int) -> int:
    """Fold the conversation into a candidate; replace the stored notes only if every batch succeeded."""
    before = await memories.get(scope)
    candidate = CandidateMemories()
    # The fold uses only get/save/save_requirements/record_failure, which the candidate provides.
    deps = replace(strategy._deps, memories=cast(MemoriesRepository, candidate))
    results = await SummaryStrategy(deps).fold(scope, budget)
    for number, result in enumerate(results, start=1):
        print(f"batch {number}: {result.outcome} -> version {result.to_version} {result.reason or ''}")
    if not results or any(result.outcome != UPDATED for result in results):
        # SKIPPED_BUSY (another fold holds the marker), ERROR, REJECTED or SKIPPED_NOTHING (too short to fold).
        print(f"rebuild not completed; stored notes kept at version {before.version if before else None}")
        return KEPT_OLD
    row = candidate.row
    assert row is not None and row.notes is not None and row.cursor is not None  # an UPDATED fold saved them
    saved = await memories.save(
        scope, row.notes, notes_tokens=row.notes_tokens, cursor=row.cursor,
        expected_version=before.version if before else None,
    )
    if not saved:
        print("the stored notes changed during the rebuild; nothing written, run it again")
        return CONFLICT
    print(f"stored notes replaced: version {before.version if before else None} -> new notes")
    return REPLACED


async def rebuild(conversation_id: UUID, *, dry_run: bool = False) -> int:
    from ai_orchestrator.container import build_container
    from ai_orchestrator.core.config_loader import load_config
    from ai_orchestrator.plugins import load_plugins
    from ai_orchestrator.settings import Settings

    settings = Settings()  # type: ignore[call-arg]
    load_plugins()
    config = load_config(settings.config_dir)
    container = build_container(settings, config)
    try:
        strategy = container.orchestrator._context  # internal tool
        if not isinstance(strategy, SummaryStrategy):
            raise SystemExit("context_strategy is not summary; nothing to rebuild")
        conversation = await container.repos.conversations.get(conversation_id)
        if conversation is None:
            raise SystemExit(f"conversation {conversation_id} not found")
        async with container.sessions() as session:
            latest = await session.scalar(
                select(AiRequest).where(AiRequest.conversation_id == conversation_id)
                .order_by(AiRequest.started_at.desc()).limit(1)
            )
        if latest is None:
            raise SystemExit("the conversation has no requests to attribute the model usage to")
        scope = MemoryScope(
            conversation_id=conversation.id, user_id=conversation.user_id, workspace_id=conversation.workspace_id,
            project_id=conversation.project_id, request_id=latest.id, started_at=datetime.now(UTC),
            trace_id=f"memory-rebuild-{conversation_id}",
        )
        if dry_run:
            row = await container.repos.memories.raw(conversation_id)
            print(f"current notes version: {row.version if row else None}; would refold and replace them")
            return 0
        budget = min(profile.history_tokens for profile in config.budget.profiles.values())
        return await rebuild_notes(strategy, container.repos.memories, scope, budget)
    finally:
        await container.http.aclose()
        await container.engine.dispose()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("conversation_id", type=UUID)
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO)
    raise SystemExit(asyncio.run(rebuild(args.conversation_id, dry_run=args.dry_run)))


if __name__ == "__main__":
    main()
