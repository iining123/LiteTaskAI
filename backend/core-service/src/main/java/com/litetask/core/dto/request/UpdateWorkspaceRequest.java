package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Request body for the update-workspace operation. Carries the workspace fields that can
 * be changed; only the provided (non-null) fields are applied.
 */
@Schema(description = "UpdateWorkspaceRequest")
public record UpdateWorkspaceRequest(
    /** The updated workspace name. */
    String name,
    /** The updated workspace description. */
    String description,
    /** The ID of the file to use as the workspace icon. */
    UUID iconFileId
) {}
