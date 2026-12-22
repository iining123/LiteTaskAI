package com.litetask.identity.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/**
 * Request body for the refresh-token operation. Carries the refresh token used to obtain a
 * new access token.
 */
@Schema(description = "Refresh token request")
public record RefreshTokenRequest(
    @Schema(description = "Refresh token", writeOnly = true)
    @NotBlank(message = "Refresh token cannot be blank")
    String refreshToken
) {}
