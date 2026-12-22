"""后台任务管理：编排任务在提交请求时立即启动，与 SSE 推送并行运行。

不能用 FastAPI 的 BackgroundTasks：它要等响应发送完才执行，而 SSE 响应要等编排产生事件才结束，两者会互相等待。
这里保存任务引用（防止被垃圾回收），并在服务关闭时统一取消。
"""

import asyncio
import logging
from collections.abc import Coroutine
from typing import Any

log = logging.getLogger(__name__)


class TaskSupervisor:
    def __init__(self) -> None:
        self._tasks: set[asyncio.Task] = set()

    def spawn(self, coro: Coroutine[Any, Any, Any], *, name: str) -> asyncio.Task:
        task = asyncio.create_task(coro, name=name)
        self._tasks.add(task)
        task.add_done_callback(self._on_done)
        return task

    def _on_done(self, task: asyncio.Task) -> None:
        self._tasks.discard(task)
        if not task.cancelled() and task.exception() is not None:
            log.error("后台任务 %s 异常结束", task.get_name(), exc_info=task.exception())

    async def shutdown(self) -> None:
        for task in list(self._tasks):
            task.cancel()
        await asyncio.gather(*self._tasks, return_exceptions=True)
