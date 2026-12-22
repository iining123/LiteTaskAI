package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.notification.NotificationApplicationService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.dto.event.CommentNotificationPayload;
import com.litetask.infra.dto.event.IssueNotificationPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes all {@code notification.#} events from {@link RabbitMQConfig#NOTIFICATION_QUEUE}.
 *
 * <p>Reads the raw message body and parses it with the injected {@link ObjectMapper} into
 * {@code EventEnvelope<JsonNode>}. This bypasses the {@code __TypeId__} header entirely, so the
 * same listener handles both producers uniformly: core-service (which sends a plain {@code Map}) and
 * any future publisher that sends a typed {@link EventEnvelope}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationConsumer {

    private final ObjectMapper objectMapper;
    private final NotificationApplicationService notificationApplicationService;

    /**
     * Listener for {@code notification.issue.assigned} / {@code notification.comment.mentioned} /
     * {@code notification.issue.state.changed} messages on {@link RabbitMQConfig#NOTIFICATION_QUEUE}.
     * Deserializes the typed payload and delegates to {@link NotificationApplicationService}. An
     * unparseable envelope or payload throws {@link AmqpConsumeException} so the retry/DLQ advice
     * chain moves the message aside.
     */
    @RabbitListener(queues = RabbitMQConfig.NOTIFICATION_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());

        String eventType = envelope.getEventType();
        UUID eventId = envelope.getEventId();
        JsonNode payload = envelope.getPayload();

        log.info("Received notification event eventId={} type={}", eventId, eventType);
        try {
            switch (eventType == null ? "" : eventType) {
                case "notification.issue.assigned" -> {
                    IssueNotificationPayload p = objectMapper.treeToValue(payload, IssueNotificationPayload.class);
                    notificationApplicationService.consumeIssueAssigned(eventId, p);
                }
                case "notification.comment.mentioned" -> {
                    CommentNotificationPayload p = objectMapper.treeToValue(payload, CommentNotificationPayload.class);
                    notificationApplicationService.consumeCommentMentioned(eventId, p);
                }
                case "notification.issue.state.changed" -> {
                    IssueNotificationPayload p = objectMapper.treeToValue(payload, IssueNotificationPayload.class);
                    notificationApplicationService.consumeIssueStateChanged(eventId, p);
                }
                default -> log.warn("Ignoring unsupported notification eventType={} eventId={}", eventType, eventId);
            }
        } catch (JsonProcessingException e) {
            // Poison payload — surface the failure so the retry/DLQ policy can move it aside.
            log.error("Failed to deserialize notification payload eventId={} type={}", eventId, eventType, e);
            throw new AmqpConsumeException("Unparseable notification payload for " + eventType, e);
        }
    }

    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body, new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse notification message envelope", e);
            throw new AmqpConsumeException("Unparseable notification message envelope", e);
        }
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
