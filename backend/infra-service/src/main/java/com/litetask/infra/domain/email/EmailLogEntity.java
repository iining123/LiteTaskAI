package com.litetask.infra.domain.email;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Audit record of one outbound email, mapping the {@code email_logs} table.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("email_logs")
public class EmailLogEntity extends BaseEntity {
    /** Recipient email address. */
    private String toEmail;
    /** Email subject. */
    private String subject;
    /** Email body content. */
    private String body;
    /** See {@link EmailType}. */
    private String type;
    /** See {@link EmailLogStatus}. */
    private String status;
    /** Error detail when sending failed. */
    private String errorMessage;
    /** Event identifier associated with this email log entry. */
    private UUID eventId;
    /** When the email was sent. */
    private LocalDateTime sentAt;
}
