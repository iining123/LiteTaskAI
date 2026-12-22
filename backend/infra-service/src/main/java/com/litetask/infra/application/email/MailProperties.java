package com.litetask.infra.application.email;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outbound-mail configuration bound to {@code litetask.mail}.
 */
@Data
@ConfigurationProperties(prefix = "litetask.mail")
public class MailProperties {

    /** Sender address used on outgoing mail. */
    private String from = "noreply@litetask.local";

    /** Base URL the reset token is appended to when building password-reset links. */
    private String resetBaseUrl = "http://localhost:3000/reset-password?token=";
}
