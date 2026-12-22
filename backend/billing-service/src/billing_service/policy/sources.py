import asyncio
import logging
import tempfile
from collections.abc import Awaitable, Callable
from pathlib import Path
from typing import Any

log = logging.getLogger(__name__)
ChangeCallback = Callable[[], Awaitable[None]]


class PolicySourceUnavailable(RuntimeError):
    pass


class FilePolicySource:
    name = "file"

    def __init__(self, path: Path):
        self.path = Path(path)

    async def read(self) -> str:
        try:
            return await asyncio.to_thread(self.path.read_text, encoding="utf-8")
        except OSError as exc:
            raise PolicySourceUnavailable("The policy file could not be read") from exc

    async def watch(self, callback: ChangeCallback) -> None:
        return None

    async def close(self) -> None:
        return None


class NacosPolicySource:
    name = "nacos"
    data_id = "billing.yaml"
    group = "LITETASK"

    def __init__(self, server_addr: str, username: str | None = None, password: str | None = None):
        self.server_addr = server_addr
        self.username = username
        self.password = password
        self._client: Any = None
        self._client_lock = asyncio.Lock()
        self._watch_lock = asyncio.Lock()
        self._loop: asyncio.AbstractEventLoop | None = None
        self._callback: ChangeCallback | None = None
        self._watching = False
        self._closed = False
        self._callbacks: set[asyncio.Task[None]] = set()
        self._cache = tempfile.TemporaryDirectory(prefix="billing-nacos-")

    def _create_client(self) -> Any:
        import nacos

        sdk_logger = logging.getLogger("nacos.client")
        sdk_logger.setLevel(logging.CRITICAL)
        if not sdk_logger.handlers:
            sdk_logger.addHandler(logging.NullHandler())
        client = nacos.NacosClient(
            self.server_addr,
            username=self.username,
            password=self.password,
            logDir=str(Path(self._cache.name) / "logs"),
            log_level="CRITICAL",
        )
        client.set_options(
            default_timeout=3,
            pulling_timeout=5,
            no_snapshot=True,
            failover_base=str(Path(self._cache.name) / "failover"),
            snapshot_base=str(Path(self._cache.name) / "snapshot"),
        )
        return client

    async def _get_client(self) -> Any:
        async with self._client_lock:
            if self._closed:
                raise PolicySourceUnavailable("The policy source is closed")
            if self._client is None:
                try:
                    self._client = await asyncio.to_thread(self._create_client)
                except Exception as exc:
                    raise PolicySourceUnavailable("The policy source is unavailable") from exc
            return self._client

    async def read(self) -> str:
        client = await self._get_client()
        try:
            content = await asyncio.to_thread(
                client.get_config, self.data_id, self.group, timeout=3, no_snapshot=True
            )
        except Exception as exc:
            raise PolicySourceUnavailable("The policy source is unavailable") from exc
        if content is None:
            return ""
        if not isinstance(content, str):
            raise PolicySourceUnavailable("The policy source returned an unsupported response")
        return content

    async def watch(self, callback: ChangeCallback) -> None:
        async with self._watch_lock:
            if self._closed:
                raise PolicySourceUnavailable("The policy source is closed")
            self._callback = callback
            self._loop = asyncio.get_running_loop()
            if self._watching:
                return
            client = await self._get_client()
            try:
                await asyncio.to_thread(
                    client.add_config_watchers, self.data_id, self.group, [self._notify], content=" "
                )
            except Exception as exc:
                raise PolicySourceUnavailable("The policy listener could not be registered") from exc
            self._watching = True

    def _notify(self, event: dict[str, Any]) -> None:
        if self._closed or self._loop is None or self._loop.is_closed():
            return
        try:
            self._loop.call_soon_threadsafe(self._schedule_change)
        except RuntimeError:
            return

    def _schedule_change(self) -> None:
        if self._closed or self._callback is None or self._callbacks:
            return
        task = asyncio.create_task(self._deliver_change())
        self._callbacks.add(task)
        task.add_done_callback(self._callbacks.discard)

    async def _deliver_change(self) -> None:
        if self._callback is None:
            return
        try:
            await self._callback()
        except Exception as exc:
            log.warning("Policy listener failed error_type=%s", type(exc).__name__)

    async def close(self) -> None:
        self._closed = True
        if self._watching and self._client is not None:
            try:
                await asyncio.to_thread(
                    self._client.remove_config_watcher,
                    self.data_id,
                    self.group,
                    self._notify,
                    remove_all=True,
                )
            except Exception as exc:
                log.warning("Policy listener cleanup failed error_type=%s", type(exc).__name__)
        self._watching = False
        for task in self._callbacks:
            task.cancel()
        if self._callbacks:
            await asyncio.gather(*self._callbacks, return_exceptions=True)
        self._callbacks.clear()
        await asyncio.to_thread(self._cache.cleanup)
