package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for the change-password operation. Carries the authenticated user's current
 * password and the new password (at least 8 characters) it should be replaced with.
 */
@Schema(description = "Change password request")
public record ChangePasswordRequest(
    @Schema(description = "Current password", format = "password", writeOnly = true)
    @NotBlank(message = "Old password cannot be blank")
    String oldPassword,

    @Schema(description = "New password", format = "password", writeOnly = true)
    @NotBlank(message = "New password cannot be blank")
    @Size(min = 8, message = "New password must be at least 8 characters long")
    String newPassword
) {}
