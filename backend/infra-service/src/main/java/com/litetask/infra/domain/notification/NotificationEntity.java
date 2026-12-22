package com.litetask.infra.domain.notification;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A single in-app notification addressed to {@code receiverId}.
 *
 * <p>{@code read} is a Java keyword, so the boolean flag is exposed as {@link #readFlag}
 * and explicitly mapped to the {@code read} column.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("notifications")
public class NotificationEntity extends BaseEntity {
    /** ID of the user the notification is addressed to. */
    private UUID receiverId;
    /** See {@link NotificationType}. */
    private String type;
    /** Notification title. */
    private String title;
    /** Notification body text. */
    private String content;
    /** ISSUE | COMMENT */
    private String targetType;
    /** ID of the target entity referenced by {@link #targetType}. */
    private UUID targetId;
    /** ID of the workspace the notification relates to. */
    private UUID workspaceId;
    /** ID of the project the notification relates to. */
    private UUID projectId;
    /** ID of the user who triggered the notification. */
    private UUID actorId;

    /** Whether the notification has been read (maps the {@code read} column). */
    @TableField("read")
    private Boolean readFlag;

    /** When the notification was read. */
    private LocalDateTime readAt;

    /** MQ eventId that produced this row, for traceability. */
    private UUID eventId;
}
