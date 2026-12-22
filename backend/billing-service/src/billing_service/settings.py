from pathlib import Path
from typing import Literal

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")

    service_name: str = "billing-service"
    port: int = 8085
    database_url: str
    redis_url: str
    rabbitmq_url: str = "amqp://guest:guest@rabbitmq:5672/"
    core_service_url: str = "http://core-service:8082"
    orchestrator_url: str = "http://ai-orchestrator:8000"
    expiry_review_enabled: bool = True
    policy_source: Literal["file", "nacos"] = "file"
    policy_file: Path = Path("config/billing.yaml")
    policy_snapshot_path: Path = Path("state/billing.snapshot.yaml")
    nacos_server_addr: str = "nacos:8848"
    nacos_username: str | None = None
    nacos_password: str | None = None
    dependency_timeout_seconds: float = Field(default=5, gt=0, le=30)
    cache_refresh_seconds: float = Field(default=3, gt=0, le=5)
    log_level: str = "INFO"
    mq_enabled: bool = True
    reconcile_fix: bool = False
