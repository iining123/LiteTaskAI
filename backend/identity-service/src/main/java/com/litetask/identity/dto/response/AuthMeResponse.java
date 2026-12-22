package com.litetask.identity.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Response body for the current-identity (me) operation. Carries the profile of the
 * authenticated user.
 */
@Schema(description = "Current identity response")
public record AuthMeResponse(
    /** Unique identifier of the user. */
    UUID userId,
    /** Account email address. */
    String email,
    /** User's display name. */
    String displayName,
    /** Current account status. */
    String status,
    /** Identifier of the user's avatar file, if any. */
    UUID avatarFileId,
    /** User's timezone. */
    String timezone,
    /** User's locale. */
    String locale
) {}
