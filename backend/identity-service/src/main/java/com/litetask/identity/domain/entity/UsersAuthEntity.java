package com.litetask.identity.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import com.litetask.identity.domain.enums.UserStatus;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import java.util.UUID;

/**
 * User authentication record, mapping to the {@code users_auth} table.
 *
 * <p>Owns the credential and identity data for the identity domain: email (stored lower-case),
 * the password hash produced by Spring Security's {@code PasswordEncoder}, display name,
 * {@link UserStatus}, an optional avatar file reference, and user-level timezone/locale
 * preferences.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("users_auth")
public class UsersAuthEntity extends BaseEntity {
    private String email;
    private String passwordHash;
    private String displayName;
    private UserStatus status;
    private UUID avatarFileId;
    private String timezone;
    private String locale;
}
