package com.litetask.infra.integration;

import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.dto.event.PasswordResetEmailPayload;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * End-to-end pin for the {@code identity-service → infra-service} password-reset path against a
 * real RabbitMQ broker. Locks in the {@code __TypeId__}-stripping fix: before it, publishing a
 * typed {@link EventEnvelope} caused the infra container to reject the message with
 * {@code "not in the trusted packages"} before the {@code EmailConsumer(Message)} handler ran, so
 * MailHog never saw the mail and the message ended up in {@code infra.email.dlq}.
 *
 * <p>This test simulates identity's publisher by sending a typed {@link EventEnvelope} through
 * {@link RabbitTemplate#convertAndSend} (which uses the same shared
 * {@code Jackson2JsonMessageConverter}). It then asserts the message round-tripped to the consumer
 * end-to-end: {@code JavaMailSender.send} was called and the event was idempotency-stamped in
 * {@code consumed_events}.
 *
 * <p>{@code JavaMailSender} is mocked so the test doesn't depend on MailHog; the real broker still
 * exercises the converter, listener container's MDC/retry advice chain, and consumer DB write.
 */
@TestPropertySource(properties = {
        // The @MockitoBean'd JavaMailSender breaks MailHealthContributorAutoConfiguration's
        // "beans must not be empty" check (it expects at least one real sender). Disable that
        // health contributor — the SMTP layer isn't what we're exercising here.
        "management.health.mail.enabled=false"
})
class PasswordResetEnvelopeRoundTripIntegrationTest extends InfraIntegrationTestBase {

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private ConsumedEventService consumedEventService;

    @MockitoBean
    private JavaMailSender javaMailSender;

    @Test
    void typedEnvelope_isConsumedByEmailListenerAndStampedAsConsumed() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "alice@example.com", "tok-" + eventId, LocalDateTime.now().plusMinutes(30));
        EventEnvelope<PasswordResetEmailPayload> envelope = new EventEnvelope<>(
                eventId,
                MqConstants.PASSWORD_RESET_ROUTING_KEY,
                LocalDateTime.now(),
                payload);

        rabbitTemplate.convertAndSend(
                MqConstants.EMAIL_EXCHANGE,
                MqConstants.PASSWORD_RESET_ROUTING_KEY,
                envelope);

        // The listener container's retry/DLQ + MDC advice + the @RabbitListener(Message) parse path
        // all run between publish and observable side effects. 30s upper bound matches the retry
        // schedule on the existing EmailDlqIntegrationTest.
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            verify(javaMailSender, atLeastOnce()).send(any(SimpleMailMessage.class));
            assertThat(consumedEventService.alreadyConsumed(eventId, RabbitMQConfig.EMAIL_CONSUMER))
                    .as("eventId must be marked consumed exactly once the listener succeeds")
                    .isTrue();
        });

        ArgumentCaptor<SimpleMailMessage> sent = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender, atLeastOnce()).send(sent.capture());
        SimpleMailMessage mail = sent.getValue();
        assertThat(mail.getTo()).contains("alice@example.com");
        assertThat(mail.getText()).contains(payload.token());
    }
}
