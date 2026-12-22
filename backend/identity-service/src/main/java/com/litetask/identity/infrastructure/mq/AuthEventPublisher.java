package com.litetask.identity.infrastructure.mq;

import com.litetask.common.mq.EventEnvelope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Publishes identity/auth events to RabbitMQ for downstream consumers.
 *
 * <p>Every event is wrapped in a shared {@link EventEnvelope} carrying a random message id, an event
 * type string, and a timestamp. {@link #publishPasswordReset} publishes the {@code email.password.reset}
 * event to the email exchange declared in {@link AuthRabbitConfig} using the password-reset routing key,
 * deferring the actual send until after the surrounding database transaction commits (see the method
 * documentation).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthEventPublisher {

    private final RabbitTemplate rabbitTemplate;

    public record PasswordResetPayload(
        String email,
        String token,
        LocalDateTime expiresAt
    ) {}

    /**
     * Publishes an {@code email.password.reset} event.
     *
     * <p>Defers the actual {@code convertAndSend} until <em>after</em> the surrounding database
     * transaction commits. Publishing inside the transaction risks sending a reset email that
     * points at a token which never got persisted (if the transaction rolls back). When no
     * transaction is active the message is published immediately. If the post-commit send fails
     * (broker down), the exception is logged by Spring — the token is already committed, so the
     * user can still reset via a future request; this is the accepted MVP limitation vs. a full
     * local-outbox for identity-service.
     */
    public void publishPasswordReset(String email, String token, LocalDateTime expiresAt) {
        PasswordResetPayload payload = new PasswordResetPayload(email, token, expiresAt);
        EventEnvelope<PasswordResetPayload> envelope = new EventEnvelope<>(
            UUID.randomUUID(),
            "email.password.reset",
            LocalDateTime.now(),
            payload
        );
        Runnable send = () -> {
            log.info("Publishing password reset event for email: {}", email);
            rabbitTemplate.convertAndSend(
                AuthRabbitConfig.EMAIL_EXCHANGE,
                AuthRabbitConfig.PASSWORD_RESET_ROUTING_KEY,
                envelope
            );
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send.run();
                }
            });
        } else {
            send.run();
        }
    }
}

