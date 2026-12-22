package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.document.ProjectDocumentStatusService;
import com.litetask.infra.config.RabbitMQConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code rag.document.indexed} / {@code rag.document.failed} from
 * {@link RabbitMQConfig#RAG_DOCUMENT_QUEUE} (published by ai-service) and updates the matching
 * {@code project_documents} row's status. Reads the raw body into {@code EventEnvelope<JsonNode>}
 * so the {@code __TypeId__}-free wire format from ai-service is handled uniformly.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentIndexResultConsumer {

    private final ObjectMapper objectMapper;
    private final ProjectDocumentStatusService statusService;

    /**
     * Listener for {@code rag.document.indexed} / {@code rag.document.failed} messages on
     * {@link RabbitMQConfig#RAG_DOCUMENT_QUEUE}. Delegates to {@link ProjectDocumentStatusService} to
     * update the matching {@code project_documents} row. A missing/invalid envelope or a missing
     * {@code documentId} throws {@link AmqpConsumeException} so the retry/DLQ advice chain moves the
     * message aside.
     */
    @RabbitListener(queues = RabbitMQConfig.RAG_DOCUMENT_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());
        UUID eventId = envelope.getEventId();
        String eventType = envelope.getEventType();
        JsonNode payload = envelope.getPayload();

        log.info("Received rag document result event eventId={} type={}", eventId, eventType);
        if (payload == null) {
            throw new AmqpConsumeException("rag document result missing payload eventId=" + eventId, null);
        }
        UUID documentId = uuid(payload, "documentId");
        if (documentId == null) {
            throw new AmqpConsumeException("rag document result missing documentId eventId=" + eventId, null);
        }
        switch (eventType == null ? "" : eventType) {
            case RabbitMQConfig.RAG_DOCUMENT_INDEXED -> statusService.markIndexed(eventId, documentId);
            case RabbitMQConfig.RAG_DOCUMENT_FAILED -> statusService.markFailed(eventId, documentId, text(payload, "errorCode"));
            default -> log.warn("Ignoring unsupported rag document result eventType={} eventId={}", eventType, eventId);
        }
    }

    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body, new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse rag document result message envelope", e);
            throw new AmqpConsumeException("Unparseable rag document result message envelope", e);
        }
    }

    private static UUID uuid(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        try {
            return UUID.fromString(v.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node == null ? null : node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
