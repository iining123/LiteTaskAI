package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A workspace as returned by {@code POST /api/v1/workspaces} (create) and
 * {@code GET /api/v1/workspaces} (list), carrying the caller's role in the workspace.
 */
@Schema(description = "WorkspaceResponse")
public record WorkspaceResponse(
    /** Workspace id. */
    UUID id,
    /** Workspace name. */
    String name,
    /** Workspace description. */
    String description,
    /** Caller's role in the workspace. */
    String role,
    /** Current user's role in the workspace (same value as {@code role}). */
    String currentUserRole,
    /** File id of the workspace icon, or null when not set. */
    UUID iconFileId,
    /** Download URL for the workspace icon, or null when no icon. */
    String iconUrl,
    /** When the workspace was created. */
    LocalDateTime createdAt
) {}
