package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Full workspace detail including the current user's role and member/project counts. Returned by
 * {@code GET /api/v1/workspaces/{workspaceId}} and also by the workspace update and restore
 * endpoints.
 */
@Schema(description = "WorkspaceDetailResponse")
public record WorkspaceDetailResponse(
    /** Workspace id. */
    UUID id,
    /** Workspace name. */
    String name,
    /** Workspace description. */
    String description,
    /** Id of the workspace owner. */
    UUID ownerId,
    /** Caller's role in the workspace, or null when not a member. */
    String currentUserRole,
    /** File id of the workspace icon, or null when not set. */
    UUID iconFileId,
    /** Number of members in the workspace. */
    Integer memberCount,
    /** Number of projects in the workspace. */
    Integer projectCount,
    /** When the workspace was created. */
    LocalDateTime createdAt,
    /** When the workspace was last updated. */
    LocalDateTime updatedAt
) {}
