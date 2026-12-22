from uuid import UUID


def quota(workspace_id: UUID, period_key: str) -> str:
    return f"billing:{{{workspace_id}}}:q:{period_key}"


def member(workspace_id: UUID, user_id: UUID, period_key: str) -> str:
    return f"billing:{{{workspace_id}}}:m:{user_id}:{period_key}"


def members_pattern(workspace_id: UUID, period_key: str) -> str:
    return f"billing:{{{workspace_id}}}:m:*:{period_key}"
