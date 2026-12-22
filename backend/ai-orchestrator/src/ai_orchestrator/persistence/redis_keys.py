"""Redis 键（文档 7.2），统一前缀 ai:。请求结束后保留 1 小时用于重放。"""

from uuid import UUID

PREFIX = "ai"
RETAIN_AFTER_FINISH_SECONDS = 3600


def request_events(request_id: UUID) -> str:
    return f"{PREFIX}:req:{request_id}:events"


def request_seq(request_id: UUID) -> str:
    return f"{PREFIX}:req:{request_id}:seq"


def request_state(request_id: UUID) -> str:
    return f"{PREFIX}:req:{request_id}:state"


def user_running(user_id: UUID) -> str:
    return f"{PREFIX}:user:{user_id}:running"


def workspace_running(workspace_id: UUID) -> str:
    return f"{PREFIX}:workspace_running:{workspace_id}"


def memory_fold(conversation_id: UUID) -> str:
    """“正在压缩”标记（记忆系统文档 7.3）：同一对话同时只跑一个压缩，下一轮回答前先等它。"""
    return f"{PREFIX}:conv:{conversation_id}:memory_fold"
