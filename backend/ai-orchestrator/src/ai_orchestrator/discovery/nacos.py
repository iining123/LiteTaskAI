"""启动时注册、定时心跳、退出时注销。

注意：注册的 IP 必须是 Gateway 能访问到的容器 IP（DISCOVERY_IP），不能是 127.0.0.1。
compose 中 ai-orchestrator 不写 container_name，才能用 --scale 起多个副本。
"""

from ai_orchestrator.settings import Settings


class NacosRegistrar:
    def __init__(self, settings: Settings) -> None:
        self._settings = settings

    async def start(self) -> None:
        raise NotImplementedError

    async def stop(self) -> None:
        raise NotImplementedError
