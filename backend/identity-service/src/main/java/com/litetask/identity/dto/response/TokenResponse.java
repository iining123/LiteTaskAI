package com.litetask.identity.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Response body for token-issuing operations. Carries the JWT access token, the refresh token
 * and the access token's expiry in seconds.
 */
@Schema(description = "Token response")
public record TokenResponse(
    @Schema(description = "JWT access token")
    String accessToken,
    @Schema(description = "Refresh token")
    String refreshToken,
    @Schema(description = "Access token expiry in seconds")
    long expiresIn
) {}
