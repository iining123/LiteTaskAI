"""单次请求的 Runtime Budget（文档 4.3）。Orchestrator 每一步先查预算再决策。"""

import time
from collections.abc import Callable
from dataclasses import dataclass, field

from ai_orchestrator.core.config_models import BudgetProfile


@dataclass
class RuntimeBudget:
    max_tokens: int
    max_steps: int
    max_parallel_agents: int
    deadline: float  # time.monotonic() 时间点
    used_tokens: int = 0
    steps: int = 0
    _clock: Callable[[], float] = field(default=time.monotonic, repr=False)

    @classmethod
    def from_profile(cls, profile: BudgetProfile, allowed_tokens: int | None) -> "RuntimeBudget":
        max_tokens = profile.max_tokens if allowed_tokens is None else min(profile.max_tokens, allowed_tokens)
        return cls(
            max_tokens=max_tokens,
            max_steps=profile.max_steps,
            max_parallel_agents=profile.max_parallel_agents,
            deadline=time.monotonic() + profile.max_duration_seconds,
        )

    def charge(self, tokens: int) -> None:
        self.used_tokens += tokens

    def next_step(self) -> None:
        self.steps += 1

    @property
    def remaining_tokens(self) -> int:
        return max(self.max_tokens - self.used_tokens, 0)

    def exhausted_reason(self) -> str | None:
        """返回预算用尽的原因；未用尽返回 None。"""
        if self.used_tokens >= self.max_tokens:
            return "TOKENS"
        if self.steps >= self.max_steps:
            return "STEPS"
        if self._clock() >= self.deadline:
            return "DURATION"
        return None
