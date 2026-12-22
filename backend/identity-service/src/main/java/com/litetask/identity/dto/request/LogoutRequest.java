package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/**
 * Request body for the logout operation. Carries the refresh token to revoke.
 */
@Schema(description = "Logout request")
public record LogoutRequest(
    @Schema(description = "Refresh token to revoke", writeOnly = true)
    @NotBlank(message = "Refresh token cannot be blank")
    String refreshToken
) {}
