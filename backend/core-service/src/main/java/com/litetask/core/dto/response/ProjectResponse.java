package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A project as listed under a workspace, returned by the workspace project endpoints under
 * {@code /api/v1}: list ({@code GET /workspaces/{workspaceId}/projects}) and create
 * ({@code POST /workspaces/{workspaceId}/projects}).
 *
 * @param id                   project id
 * @param workspaceId          id of the workspace the project belongs to
 * @param name                 project name
 * @param identifier           project identifier (key)
 * @param description          project description
 * @param status               project status
 * @param currentUserRole      role of the current user in the project
 * @param defaultStatesCreated whether the project's default issue states were created
 * @param createdAt            when the project was created
 */
@Schema(description = "ProjectResponse")
public record ProjectResponse(
    UUID id,
    UUID workspaceId,
    String name,
    String identifier,
    String description,
    String status,
    String currentUserRole,
    Boolean defaultStatesCreated,
    LocalDateTime createdAt
) {}
