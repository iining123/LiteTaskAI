package com.litetask.identity.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Issued refresh token, mapping to the {@code refresh_tokens} table.
 *
 * <p>Only the SHA-256 hash of the raw token is stored in {@code tokenHash}; the raw value is
 * never persisted. A token is {@code revoked} on rotation (reuse), logout, or password change,
 * and also expires after 14 days.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("refresh_tokens")
public class RefreshTokenEntity extends BaseEntity {
    private UUID userId;
    private String tokenHash;
    private Boolean revoked;
    private LocalDateTime expiresAt;
}
