package com.litetask.core.domain.user;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.IdType;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * User profile entity mapping the {@code core.user_profiles} table.
 *
 * <p>Holds the profile metadata (display name, avatar, timezone, locale) for a user whose account
 * lives in {@code identity.users_auth}; keyed by the same client-assigned {@code user_id}.
 */
@Data
@TableName("user_profiles")
public class UserProfileEntity {
    /** Primary key, client-assigned; same UUID as the owning {@code identity.users_auth} row. */
    @TableId(value = "user_id", type = IdType.INPUT)
    private UUID userId;
    /** Display name shown across the product. */
    private String displayName;
    /** File id of the user's avatar image, if any. */
    private UUID avatarFileId;
    /** Preferred timezone identifier. */
    private String timezone;
    /** Preferred locale (e.g. language) for the user. */
    private String locale;

    /** Audit timestamp auto-filled on insert. */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    /** Audit timestamp auto-filled on both insert and update. */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
