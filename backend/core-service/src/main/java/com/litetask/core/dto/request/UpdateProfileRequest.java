package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Request body for the update-my-profile operation. Carries the user-profile fields that
 * can be changed; only the provided (non-null) fields are applied.
 */
@Schema(description = "UpdateProfileRequest")
public record UpdateProfileRequest(
    /** The updated display name of the user. */
    String displayName,
    /** The ID of the file to use as the profile avatar. */
    UUID avatarFileId,
    /** The updated timezone of the user, e.g. Australia/Sydney. */
    String timezone,
    /** The updated locale of the user, e.g. zh-CN. */
    String locale
) {}
