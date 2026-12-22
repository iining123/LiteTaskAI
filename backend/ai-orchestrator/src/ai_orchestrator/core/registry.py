"""插件注册表，所有插件点共用（文档 4.5）。

每个插件点在自己的 base.py 里创建一个 Registry，实现类用装饰器按名字注册，
配置文件按名字引用。名字未注册时 get() 抛 UnknownPluginError，服务拒绝启动。
"""

from collections.abc import Callable
from typing import Generic, TypeVar

from ai_orchestrator.core.errors import UnknownPluginError

T = TypeVar("T")


class Registry(Generic[T]):
    def __init__(self, kind: str) -> None:
        self.kind = kind
        self._items: dict[str, T] = {}

    def register(self, name: str) -> Callable[[T], T]:
        def decorator(obj: T) -> T:
            if name in self._items:
                raise ValueError(f"{self.kind} 插件重复注册: {name}")
            self._items[name] = obj
            return obj

        return decorator

    def get(self, name: str) -> T:
        try:
            return self._items[name]
        except KeyError:
            raise UnknownPluginError(self.kind, name, sorted(self._items)) from None

    def __contains__(self, name: str) -> bool:
        return name in self._items

    def names(self) -> list[str]:
        return sorted(self._items)
