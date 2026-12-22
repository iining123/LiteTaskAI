package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.WorkspaceRole;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/workspaces} (create workspace): describes a new
 * workspace.
 */
@Schema(description = "CreateWorkspaceRequest")
public record CreateWorkspaceRequest(
    /** Workspace name. */
    String name,

    /** Workspace description. */
    String description,

    /** Id of the uploaded file used as the workspace icon. */
    UUID iconFileId
) {}
