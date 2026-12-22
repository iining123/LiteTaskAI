package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.email.EmailApplicationService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.dto.event.PasswordResetEmailPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code email.#} events from {@link RabbitMQConfig#EMAIL_QUEUE}. See
 * {@link NotificationConsumer} for why the body is parsed manually with {@link ObjectMapper}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailConsumer {

    private final ObjectMapper objectMapper;
    private final EmailApplicationService emailApplicationService;

    /**
     * Listener for {@code email.#} messages on {@link RabbitMQConfig#EMAIL_QUEUE}. Only
     * {@code email.password.reset} is handled: the payload is deserialized and delegated to
     * {@link EmailApplicationService#consumePasswordReset}. An unparseable envelope or payload throws
     * {@link NotificationConsumer.AmqpConsumeException} so the retry/DLQ advice chain moves the
     * message aside.
     */
    @RabbitListener(queues = RabbitMQConfig.EMAIL_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope;
        try {
            envelope = objectMapper.readValue(message.getBody(),
                    new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse email message envelope", e);
            throw new NotificationConsumer.AmqpConsumeException("Unparseable email message envelope", e);
        }

        String eventType = envelope.getEventType();
        UUID eventId = envelope.getEventId();
        JsonNode payload = envelope.getPayload();

        log.info("Received email event eventId={} type={}", eventId, eventType);
        try {
            if ("email.password.reset".equals(eventType)) {
                PasswordResetEmailPayload p = objectMapper.treeToValue(payload, PasswordResetEmailPayload.class);
                emailApplicationService.consumePasswordReset(eventId, p);
            } else {
                log.warn("Ignoring unsupported email eventType={} eventId={}", eventType, eventId);
            }
        } catch (JsonProcessingException e) {
            log.error("Failed to deserialize email payload eventId={} type={}", eventId, eventType, e);
            throw new NotificationConsumer.AmqpConsumeException("Unparseable email payload for " + eventType, e);
        }
    }
}
