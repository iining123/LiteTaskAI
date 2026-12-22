package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * Request body for the login operation. Carries the account email and password used to
 * authenticate the user and issue tokens.
 */
@Schema(description = "Login request")
public record LoginRequest(
    @Schema(description = "Account email address")
    @NotBlank(message = "Email cannot be blank")
    @Email(message = "Invalid email format")
    String email,

    @Schema(description = "Account password", format = "password", writeOnly = true)
    @NotBlank(message = "Password cannot be blank")
    String password
) {}
