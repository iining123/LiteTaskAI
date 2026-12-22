package com.litetask.infra.application.email;

import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.domain.email.EmailLogEntity;
import com.litetask.infra.domain.email.EmailLogStatus;
import com.litetask.infra.domain.email.EmailType;
import com.litetask.infra.dto.event.PasswordResetEmailPayload;
import com.litetask.infra.infrastructure.mapper.EmailLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Sends outbound emails in response to consumed MQ events and records the outcome to
 * {@code email_logs}.
 *
 * <p>SMTP is inherently non-transactional, so this service deliberately avoids a single
 * {@code @Transactional} boundary around the send + log: the {@code email_log} row is written as an
 * independent auto-committed insert so an audit row survives even when the send fails (and the
 * failure propagates to the retry/DLQ policy). {@code consumed_events} is marked only after a
 * successful send, so a failed attempt is retried from scratch.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailApplicationService {

    private static final int MAX_ERROR_LEN = 1000;
    private static final int MAX_BODY_LEN = 4000;

    private final JavaMailSender javaMailSender;
    private final EmailLogMapper emailLogMapper;
    private final ConsumedEventService consumedEventService;
    private final MailProperties mailProperties;

    /**
     * Consumes an {@code email.password.reset} event: builds the reset link from
     * {@link MailProperties#getResetBaseUrl()} plus the token, sends via {@link JavaMailSender}, and
     * records the attempt in {@code email_logs}. Deduplicated against {@code consumed_events} and the
     * SENDING-lock row (insert-on-conflict) so concurrent redeliveries cannot send twice; a stale
     * SENDING lock (unchanged for more than 5 minutes) is claimed instead. A failed send records
     * FAILED and rethrows the {@link MailException} so the retry/DLQ policy applies while leaving
     * {@code consumed_events} unmarked.
     *
     * @param eventId the idempotency key of the consumed MQ event
     * @param payload the reset-email details (recipient, token, expiry)
     * @throws MailException   if the SMTP send fails
     * @throws RuntimeException if the event is concurrently being sent by another consumer or the
     *                           lock state changed during acquisition
     */
    public void consumePasswordReset(UUID eventId, PasswordResetEmailPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, RabbitMQConfig.EMAIL_CONSUMER)) {
            log.info("Skipping duplicate email.password.reset eventId={}", eventId);
            return;
        }

        String resetLink = mailProperties.getResetBaseUrl() + payload.token();
        String subject = "litetask — reset your password";
        String body = buildResetBody(resetLink, payload.expiresAt());

        // Insert SENDING log to claim the lock and prevent duplicate sending
        EmailLogEntity sendingLog = createEmailLogEntity(eventId, payload.email(), subject, body, EmailLogStatus.SENDING, null);
        int inserted = emailLogMapper.insertSendingOnConflictIgnore(sendingLog);
        if (inserted == 0) {
            EmailLogEntity existing = emailLogMapper.findActiveByEventId(eventId);
            if (existing == null) {
                throw new RuntimeException("State changed during lock acquisition for event " + eventId);
            }
            if (EmailLogStatus.SUCCESS.name().equals(existing.getStatus())) {
                log.info("Skipping duplicate email.password.reset eventId={} (already sent)", eventId);
                return;
            }

            // Status is SENDING
            LocalDateTime staleThreshold = LocalDateTime.now().minusMinutes(5);
            if (!existing.getUpdatedAt().isAfter(staleThreshold)) {
                int claimed = emailLogMapper.claimStaleSendingLock(existing.getId(), staleThreshold, LocalDateTime.now());
                if (claimed > 0) {
                    log.info("Claimed stale SENDING lock for eventId={}", eventId);
                    sendingLog.setId(existing.getId()); // Reuse the existing row id
                } else {
                    throw new RuntimeException("Conflict claiming stale lock for event " + eventId);
                }
            } else {
                log.warn("EventId={} is actively being sent by another consumer, triggering retry", eventId);
                throw new RuntimeException("Concurrent processing for event " + eventId);
            }
        }

        try {
            SimpleMailMessage mail = new SimpleMailMessage();
            mail.setFrom(mailProperties.getFrom());
            mail.setTo(payload.email());
            mail.setSubject(subject);
            mail.setText(body);
            javaMailSender.send(mail);

            sendingLog.setStatus(EmailLogStatus.SUCCESS.name());
            sendingLog.setSentAt(LocalDateTime.now());
            sendingLog.setUpdatedAt(LocalDateTime.now());
            emailLogMapper.updateStatus(sendingLog);

            consumedEventService.markConsumed(eventId, RabbitMQConfig.EMAIL_CONSUMER, "email.password.reset");
            log.info("Sent password reset email to {}", payload.email());
        } catch (MailException e) {
            log.error("Failed to send password reset email to {}", payload.email(), e);
            sendingLog.setStatus(EmailLogStatus.FAILED.name());
            sendingLog.setErrorMessage(truncate(e.getMessage()));
            sendingLog.setUpdatedAt(LocalDateTime.now());
            emailLogMapper.updateStatus(sendingLog);
            throw e;
        }
    }

    private String buildResetBody(String resetLink, LocalDateTime expiresAt) {
        return "You requested a password reset for your litetask account.\n\n"
                + "Reset link: " + resetLink + "\n\n"
                + "This link expires at " + (expiresAt != null ? expiresAt.toString() : "(unknown)") + ".\n"
                + "If you did not request a reset, you can safely ignore this email.";
    }

    private EmailLogEntity createEmailLogEntity(UUID eventId, String to, String subject, String body,
                                                EmailLogStatus status, String error) {
        EmailLogEntity entity = new EmailLogEntity();
        entity.setId(UUID.randomUUID());
        entity.setToEmail(to);
        entity.setSubject(subject);
        entity.setBody(truncate(body, MAX_BODY_LEN));
        entity.setType(EmailType.PASSWORD_RESET.name());
        entity.setStatus(status.name());
        entity.setErrorMessage(truncate(error, MAX_ERROR_LEN));
        entity.setEventId(eventId);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private String truncate(String value) {
        return truncate(value, MAX_ERROR_LEN);
    }
}
