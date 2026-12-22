package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;

/**
 * A user eligible to be added as a member of a workspace or project (registered, not already a
 * member), returned as a page by the member-candidate endpoints
 * {@code GET /api/v1/workspaces/{workspaceId}/member-candidates} and
 * {@code GET /api/v1/projects/{projectId}/member-candidates}.
 */
@Schema(description = "UserCandidateResponse")
public record UserCandidateResponse(
    /** Id of the candidate user. */
    UUID userId,
    /** Email of the candidate user. */
    String email,
    /** Display name of the candidate user (from the user profile when present). */
    String displayName,
    /** Avatar file id of the candidate user (from the user profile when present). */
    UUID avatarFileId,
    /** Download URL for the candidate's avatar, or null when no avatar. */
    String avatarUrl,
    /** Account status of the candidate user (candidate queries filter on ACTIVE). */
    String status
) {}
