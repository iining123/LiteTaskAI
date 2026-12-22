"""服务入口：uvicorn ai_orchestrator.main:app

启动顺序：日志 → 加载插件 → 加载并校验配置（失败即退出）→ 装配 → 连接 MQ → 启动后台任务 → 注册 Nacos。
"""

from contextlib import asynccontextmanager

from fastapi import FastAPI

from ai_orchestrator.api import actions, conversations, debug, health, internal_usage, requests, usage
from ai_orchestrator.api.errors import install_error_handlers
from ai_orchestrator.container import build_container
from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.logging import setup_logging
from ai_orchestrator.discovery.nacos import NacosRegistrar
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.settings import Settings


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings = Settings()  # type: ignore[call-arg]  # 必填项从环境变量读取
    setup_logging(settings.log_level)
    load_plugins()
    config = load_config(settings.config_dir)
    container = build_container(settings, config)
    app.state.container = container

    container.tasks.spawn(container.integration_events.run_writer(), name="integration-events")
    # 预留部件按开关启动；Demo A 默认全部关闭（见 settings.py）
    if settings.mq_enabled:
        # The relay connects to RabbitMQ itself and keeps retrying, so a broker outage at startup
        # only delays usage events instead of stopping the service.
        container.tasks.spawn(container.outbox_relay.run_forever(), name="outbox-relay")
    if settings.background_jobs_enabled:
        container.tasks.spawn(container.integration_events.run_cleanup_loop(), name="integration-events-purge")
        container.tasks.spawn(container.actions.run_expiry_loop(), name="action-expiry")
        container.tasks.spawn(container.orchestrator.run_stale_request_sweeper(), name="stale-request-sweeper")
        container.tasks.spawn(
            container.tracer.run_purge_loop(config.runtime.trace_retention_days), name="trace-purge"
        )
    registrar = NacosRegistrar(settings) if settings.nacos_enabled else None
    if registrar:
        await registrar.start()
    try:
        yield
    finally:
        if registrar:
            await registrar.stop()
        await container.tasks.shutdown()
        await container.integration_events.drain()
        if settings.mq_enabled:
            await container.rabbit.close()
        await container.http.aclose()
        await container.redis.aclose()
        await container.engine.dispose()


def create_app() -> FastAPI:
    app = FastAPI(title="LiteTask ai-orchestrator", lifespan=lifespan)
    install_error_handlers(app)
    for module in (health, requests, actions, conversations, usage, debug, internal_usage):
        app.include_router(module.router)
    return app


app = create_app()
