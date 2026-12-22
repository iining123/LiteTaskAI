from dataclasses import dataclass
from uuid import UUID

from ai_orchestrator.identity.base import UserContext


@dataclass(frozen=True)
class ToolCallContext:
    request_id: UUID
    user: UserContext  # 执行身份：读工具为发起人；写工具为确认人
    workspace_id: UUID
    project_id: UUID
    # 用户确认后执行写操作时，已不在任何 Agent 运行中，这两项为 None
    agent_id: str | None = None
    agent_run_id: UUID | None = None

    def template_vars(self) -> dict[str, str]:
        """Tool 路径、query、链接模板里可直接引用的上下文变量（与 config_loader.CONTEXT_VARS 一致）。"""
        return {
            "projectId": str(self.project_id),
            "workspaceId": str(self.workspace_id),
            "userId": str(self.user.user_id),
        }
