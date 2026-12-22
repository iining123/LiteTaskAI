package com.litetask.identity.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Login attempt audit record, mapping to the {@code login_logs} table.
 *
 * <p>Written for both successful and failed attempts: {@code status} is {@code SUCCESS} or
 * {@code FAILURE}, and {@code failReason} records why a failed attempt was rejected (unknown
 * user, disabled account, or wrong password).
 */
@Data
@TableName("login_logs")
public class LoginLogEntity {
    private UUID id;
    private String email;
    private String ipAddress;
    private String userAgent;
    private String status; // e.g. SUCCESS, FAILURE
    private String failReason;
    private LocalDateTime createdAt;
}
