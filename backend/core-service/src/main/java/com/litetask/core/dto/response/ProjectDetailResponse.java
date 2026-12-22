package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Detailed view of a project, returned by the project endpoints under {@code /api/v1}: get detail
 * ({@code GET /projects/{projectId}}), update ({@code PATCH /projects/{projectId}}), and restore
 * ({@code POST /projects/{projectId}/restore}).
 *
 * @param id              project id
 * @param workspaceId     id of the workspace the project belongs to
 * @param name            project name
 * @param identifier      project identifier (key)
 * @param description     project description
 * @param status          project status
 * @param currentUserRole role of the current user in the project
 * @param iconFileId      id of the project's icon file
 * @param memberCount     number of project members
 * @param issueCount      number of issues in the project
 * @param createdAt       when the project was created
 * @param updatedAt       when the project was last updated
 */
@Schema(description = "ProjectDetailResponse")
public record ProjectDetailResponse(
    UUID id,
    UUID workspaceId,
    String name,
    String identifier,
    String description,
    String status,
    String currentUserRole,
    UUID iconFileId,
    Integer memberCount,
    Integer issueCount,
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {}
