"""Demo A 实现，也是记忆系统的回退方案：从最早的一条开始丢，直到历史放得进预算。

读取范围、过滤规则和裁剪结果与改造前的 _load_history + fit 完全一致；不写笔记，after_turn 什么都不做。
"""

from dataclasses import replace

from ai_orchestrator.context.base import (
    MemoryContext,
    MemoryDeps,
    MemoryScope,
    TurnRecord,
    context_strategies,
)
from ai_orchestrator.context.history import fit_newest, to_history, visible_before

RECENT_LIMIT = 50  # 只读最近 50 条，与改造前相同


@context_strategies.register("truncate")
class TruncateStrategy:
    def __init__(self, deps: MemoryDeps | None = None) -> None:
        self._messages = deps.messages if deps is not None else None

    async def build(self, scope: MemoryScope, token_budget: int) -> MemoryContext:
        assert self._messages is not None, "TruncateStrategy.build needs MemoryDeps.messages"
        rows = await self._messages.recent_messages(scope.conversation_id, limit=RECENT_LIMIT)
        candidates = tuple(to_history(item) for item in visible_before(rows, scope))
        return self.trim(MemoryContext(None, [], candidates=candidates), token_budget)

    def trim(self, ctx: MemoryContext, token_budget: int) -> MemoryContext:
        recent = fit_newest(ctx.candidates, token_budget)
        return replace(ctx, recent=recent, dropped_messages=len(ctx.candidates) - len(recent))

    async def after_turn(self, turn: TurnRecord) -> None:
        return None
