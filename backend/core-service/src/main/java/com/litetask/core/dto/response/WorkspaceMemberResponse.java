package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.WorkspaceRole;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A workspace membership enriched with the member's user details. Returned by
 * {@code GET /api/v1/workspaces/{workspaceId}/members} and by the workspace add/update-role
 * member endpoints.
 */
@Schema(description = "WorkspaceMemberResponse")
public record WorkspaceMemberResponse(
    /** Membership row id. */
    UUID id,
    /** Id of the workspace the membership belongs to. */
    UUID workspaceId,
    /** Id of the member user. */
    UUID userId,
    /** Email of the member. */
    String email,
    /** Display name of the member (from the user profile when present). */
    String displayName,
    /** Download URL for the member's avatar, or null when no avatar. */
    String avatarUrl,
    /** Role of the member within the workspace. */
    WorkspaceRole role,
    /** When the user joined the workspace. */
    LocalDateTime joinedAt
) {}
