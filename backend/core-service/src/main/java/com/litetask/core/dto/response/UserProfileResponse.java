package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * The authenticated user's profile, returned by {@code GET /api/v1/users/me} and updated by
 * {@code PATCH /api/v1/users/me}.
 */
@Schema(description = "UserProfileResponse")
public record UserProfileResponse(
    /** Id of the user this profile belongs to. */
    UUID userId,
    /** Display name of the user. */
    String displayName,
    /** Avatar file id of the user, or null when not set. */
    UUID avatarFileId,
    /** Download URL for the user's avatar, or null when no avatar. */
    String avatarUrl,
    /** Timezone of the user. */
    String timezone,
    /** Locale of the user. */
    String locale,
    /** When the profile was created. */
    LocalDateTime createdAt,
    /** When the profile was last updated. */
    LocalDateTime updatedAt
) {}
