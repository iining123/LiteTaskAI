class ToolCallError(Exception):
    """业务 API 返回错误或超时。retryable 只对 READ 工具生效。"""

    def __init__(self, message: str, *, status_code: int | None = None, retryable: bool = False) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.retryable = retryable
