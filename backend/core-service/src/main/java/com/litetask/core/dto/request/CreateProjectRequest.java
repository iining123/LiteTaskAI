package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/workspaces/{workspaceId}/projects} (create project):
 * describes a new project within a workspace.
 */
@Schema(description = "CreateProjectRequest")
public record CreateProjectRequest(
    /** Project name. */
    String name,

    /** Project identifier. */
    String identifier,

    /** Project description. */
    String description,

    /** Id of the uploaded file used as the project icon. */
    UUID iconFileId
) {}
