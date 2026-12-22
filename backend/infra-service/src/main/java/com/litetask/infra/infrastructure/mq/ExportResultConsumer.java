package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.exportjob.ExportJobApplicationService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.dto.exportjob.ExportCompletedEventPayload;
import com.litetask.infra.dto.exportjob.ExportFailedEventPayload;
import com.litetask.infra.dto.exportjob.ExportStartedEventPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code export.issues.completed} / {@code export.issues.failed} from
 * {@link RabbitMQConfig#INFRA_EXPORT_QUEUE} and updates the matching {@code export_jobs} row.
 *
 * <p>Reads the raw message body and parses it into {@code EventEnvelope<JsonNode>}, bypassing the
 * {@code __TypeId__} header so the listener handles core-service's outbox-published map uniformly.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExportResultConsumer {

    private final ObjectMapper objectMapper;
    private final ExportJobApplicationService exportJobApplicationService;

    /**
     * Listener for {@code export.issues.started} / {@code export.issues.completed} /
     * {@code export.issues.failed} messages on {@link RabbitMQConfig#INFRA_EXPORT_QUEUE}. Deserializes
     * the typed payload and delegates to {@link ExportJobApplicationService} to update the matching
     * {@code export_jobs} row. An unparseable envelope or payload throws {@link AmqpConsumeException}
     * so the retry/DLQ advice chain moves the message aside.
     */
    @RabbitListener(queues = RabbitMQConfig.INFRA_EXPORT_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());
        String eventType = envelope.getEventType();
        UUID eventId = envelope.getEventId();
        JsonNode payload = envelope.getPayload();

        log.info("Received export result event eventId={} type={}", eventId, eventType);
        try {
            switch (eventType == null ? "" : eventType) {
                case "export.issues.started" -> {
                    ExportStartedEventPayload p = objectMapper.treeToValue(payload, ExportStartedEventPayload.class);
                    exportJobApplicationService.consumeStarted(eventId, p);
                }
                case "export.issues.completed" -> {
                    ExportCompletedEventPayload p = objectMapper.treeToValue(payload, ExportCompletedEventPayload.class);
                    exportJobApplicationService.consumeCompleted(eventId, p);
                }
                case "export.issues.failed" -> {
                    ExportFailedEventPayload p = objectMapper.treeToValue(payload, ExportFailedEventPayload.class);
                    exportJobApplicationService.consumeFailed(eventId, p);
                }
                default -> log.warn("Ignoring unsupported export result eventType={} eventId={}", eventType, eventId);
            }
        } catch (JsonProcessingException e) {
            log.error("Failed to deserialize export result payload eventId={} type={}", eventId, eventType, e);
            throw new AmqpConsumeException("Unparseable export result payload for " + eventType, e);
        }
    }

    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body, new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse export result message envelope", e);
            throw new AmqpConsumeException("Unparseable export result message envelope", e);
        }
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
