package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * Request body for the forgot-password operation. Carries the account email that a password
 * reset should be initiated for.
 */
@Schema(description = "Forgot password request")
public record ForgotPasswordRequest(
    @Schema(description = "Account email address")
    @NotBlank(message = "Email cannot be blank")
    @Email(message = "Invalid email format")
    String email
) {}
