package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Request body for the update-project operation. Carries the project fields that can be
 * changed; only the provided (non-null) fields are applied.
 */
@Schema(description = "UpdateProjectRequest")
public record UpdateProjectRequest(
    /** The updated project name. */
    String name,
    /** The updated project description. */
    String description,
    /** The updated project status. */
    String status,
    /** The ID of the file to use as the project icon. */
    UUID iconFileId
) {}
