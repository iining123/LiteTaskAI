package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for the reset-password operation. Carries the password reset token and the new
 * password (at least 8 characters) to set for the account.
 */
@Schema(description = "Reset password request")
public record ResetPasswordRequest(
    @Schema(description = "Password reset token", writeOnly = true)
    @NotBlank(message = "Reset token cannot be blank")
    String resetToken,

    @Schema(description = "New password", format = "password", writeOnly = true)
    @NotBlank(message = "New password cannot be blank")
    @Size(min = 8, message = "New password must be at least 8 characters long")
    String newPassword
) {}
