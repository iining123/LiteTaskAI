"""请求级上下文：traceId 沿用 Gateway 生成的 X-Trace-Id，贯穿日志、用量记录和下游调用。"""

from contextvars import ContextVar
from uuid import uuid4

trace_id_var: ContextVar[str] = ContextVar("trace_id", default="")


def new_trace_id() -> str:
    return "ai-" + uuid4().hex


def current_trace_id() -> str:
    return trace_id_var.get() or new_trace_id()
