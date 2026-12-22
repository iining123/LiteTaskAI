"""错误类型与错误码。对外错误沿用 demo 的 ApiResponse 格式 {code, message, data, traceId}。"""

from enum import IntEnum


class ErrorCode(IntEnum):
    """5 位错误码：前 3 位为 HTTP 状态。具体取值待与前端对齐。"""

    INVALID_ARGUMENT = 40001
    UNAUTHENTICATED = 40101
    BILLING_DENIED = 40202
    WORKSPACE_QUOTA_EXHAUSTED = 40201
    MEMBER_QUOTA_EXHAUSTED = 40203
    PROJECT_FORBIDDEN = 40301
    WORKSPACE_ADMIN_REQUIRED = 40302
    NOT_FOUND = 40401
    ACTION_ALREADY_HANDLED = 40905
    ACTION_EXPIRED = 41001
    TOO_MANY_REQUESTS = 42901
    WORKSPACE_TOO_MANY_REQUESTS = 42902
    INTERNAL = 50001
    UPSTREAM_UNAVAILABLE = 50301

    @property
    def http_status(self) -> int:
        return self.value // 100


class AiError(Exception):
    """可以返回给前端的业务错误。SSE 打开前以 JSON 返回，打开后以 error 事件返回。"""

    def __init__(self, code: ErrorCode, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


class ConfigError(Exception):
    """配置校验失败。只在启动时抛出，服务拒绝启动。"""


class UnknownPluginError(ConfigError):
    def __init__(self, kind: str, name: str, available: list[str]) -> None:
        super().__init__(f"未实现的 {kind} 插件: {name!r}（已注册: {', '.join(available) or '无'}）")
