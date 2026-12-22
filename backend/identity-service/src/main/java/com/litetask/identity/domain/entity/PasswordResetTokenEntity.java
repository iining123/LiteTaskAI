package com.litetask.identity.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Single-use password reset token, mapping to the {@code password_reset_tokens} table.
 *
 * <p>{@code expiresAt} is set to one hour after issuance; a token is only accepted while it is
 * unused ({@code used = false}) and unexpired. The random UUID token is stored as-is so it can be
 * matched exactly, and is consumed (marked {@code used = true}) by {@code resetPassword}.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("password_reset_tokens")
public class PasswordResetTokenEntity extends BaseEntity {
    private UUID userId;
    private String token;
    private Boolean used;
    private LocalDateTime expiresAt;
}
