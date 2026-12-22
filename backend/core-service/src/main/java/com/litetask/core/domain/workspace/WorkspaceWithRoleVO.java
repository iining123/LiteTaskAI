package com.litetask.core.domain.workspace;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Workspace view listing a user's workspaces together with their role in each.
 *
 * <p>Built by joining {@code core.workspaces} with {@code core.workspace_members}; adds
 * {@code user_role}, the role of the calling user in that workspace.
 */
@Data
public class WorkspaceWithRoleVO {
    /** Workspace id ({@code workspaces.id}). */
    private UUID id;
    /** Workspace name. */
    private String name;
    /** Workspace description. */
    private String description;
    /** Id of the workspace owner. */
    private UUID ownerId;
    /** File id of the workspace icon, if any. */
    private UUID iconFileId;
    /** Role of the calling user within the workspace (from {@code workspace_members.role}). */
    private String userRole;
    /** Workspace creation timestamp ({@code workspaces.created_at}). */
    private LocalDateTime createdAt;
}
