package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for the registration operation. Carries the account email, password (at least
 * 8 characters) and display name used to create a new user.
 */
@Schema(description = "Register request")
public record RegisterRequest(
    @Schema(description = "Account email address")
    @NotBlank(message = "Email cannot be blank")
    @Email(message = "Invalid email format")
    String email,

    @Schema(description = "Account password", format = "password", writeOnly = true)
    @NotBlank(message = "Password cannot be blank")
    @Size(min = 8, message = "Password must be at least 8 characters long")
    String password,

    @Schema(description = "Display name")
    @NotBlank(message = "Display name cannot be blank")
    String displayName
) {}
