"""进程级设置，全部来自环境变量。业务行为不放这里，放 config/ 下的配置文件。"""

from pathlib import Path

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")

    service_name: str = "ai-orchestrator"
    port: int = 8000
    config_dir: Path = Path("config")
    log_level: str = "INFO"

    database_url: str
    redis_url: str

    # ---- 以下部件 Demo A 暂不实现，接口已预留，默认关闭 ----
    mq_enabled: bool = False  # 账单经 outbox 发到 RabbitMQ
    rabbitmq_url: str = "amqp://guest:guest@rabbitmq:5672/"
    # 账单第一条路：请求结束后直接 HTTP 交给 billing（v1.1 3.2a）；只在 mq_enabled 时生效
    usage_direct_enabled: bool = True
    background_jobs_enabled: bool = False  # 过期动作清理、卡死请求清理
    nacos_enabled: bool = False  # 不注册时 Gateway 用 http://ai-orchestrator:8000 访问
    nacos_server_addr: str = "nacos:8848"
    discovery_ip: str | None = None
