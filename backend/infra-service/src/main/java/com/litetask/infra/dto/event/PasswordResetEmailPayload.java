package com.litetask.infra.dto.event;

import java.time.LocalDateTime;

/**
 * Mirror of {@code identity-service}'s {@code PasswordResetPayload}.
 */
public record PasswordResetEmailPayload(
        /** Recipient email address for the password-reset message. */
        String email,
        /** One-time password-reset token. */
        String token,
        /** Expiry time of the reset token. */
        LocalDateTime expiresAt
) {}
