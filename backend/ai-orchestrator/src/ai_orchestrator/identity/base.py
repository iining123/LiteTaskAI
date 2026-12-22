from collections.abc import Callable
from dataclasses import dataclass
from typing import Protocol
from uuid import UUID

from fastapi import Request

from ai_orchestrator.core.registry import Registry


@dataclass(frozen=True)
class UserContext:
    user_id: UUID
    username: str | None
    trace_id: str


class IdentityProvider(Protocol):
    """从入站请求里得到当前用户。以后换成双令牌时新增一个实现，不改调用方。"""

    async def authenticate(self, request: Request) -> UserContext: ...


# 构造约定：实现类无参数构造
identity_providers: Registry[Callable[[], IdentityProvider]] = Registry("identity_provider")
