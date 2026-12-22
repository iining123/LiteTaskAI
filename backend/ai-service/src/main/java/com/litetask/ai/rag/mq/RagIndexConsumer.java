package com.litetask.ai.rag.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.ai.rag.RagConsumedEventService;
import com.litetask.ai.rag.RagIndexService;
import com.litetask.ai.rag.RagLifecycleEvent;
import com.litetask.ai.rag.RagLifecycleHandler;
import com.litetask.ai.rag.RagSourceType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code rag.issue.index} / {@code rag.comment.index} / {@code rag.document.index} and
 * {@code rag.issue.delete} / {@code rag.comment.delete} / {@code rag.document.delete} from
 * {@link RagMqConstants#RAG_QUEUE}.
 *
 * <p>Payloads come from multiple producers with different typed records (core-service's
 * {@code IssueEventPayload} / {@code CommentEventPayload} and infra-service's
 * {@code RagDocumentEventPayload} / {@code RagDocumentDeletePayload}); ai-service does not depend
 * on those modules, so it parses the envelope into a generic {@code EventEnvelope<JsonNode>} and
 * reads fields by name.
 *
 * <p>Idempotency: {@link RagConsumedEventService#claim} atomically claims {@code (eventId, ai-rag)};
 * a redelivered duplicate is ACK'd without re-indexing. The actual indexing is dispatched onto
 * the RAG executor and the consumer ACKs immediately — the indexing job lifecycle is tracked in
 * {@code rag_index_jobs}. traceId / eventId / userId are in MDC courtesy of the common-mq advice
 * chain (which now reads them from AMQP headers, including eventId) and propagate into the async
 * task via {@code MdcTaskDecorator}.
 *
 * <p>Malformed events (missing required fields) are rejected BEFORE the idempotent claim so they
 * go through retry → DLQ instead of being silently swallowed by the consumed-events ledger.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagIndexConsumer {

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final RagConsumedEventService consumedEventService;
    private final RagIndexService ragIndexService;
    private final RagLifecycleHandler lifecycleHandler;

    @RabbitListener(queues = {RagMqConstants.RAG_QUEUE, RagMqConstants.LIFECYCLE_QUEUE})
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());
        UUID eventId = envelope.getEventId();
        String eventType = envelope.getEventType();
        JsonNode payload = envelope.getPayload();

        log.info("Received rag event eventId={} type={}", eventId, eventType);

        if (RagMqConstants.LIFECYCLE_EVENTS.contains(eventType)) {
            handleLifecycle(eventId, eventType, payload);
            return;
        }

        // Validate required fields BEFORE claiming the idempotency ledger: a malformed message
        // must reach the retry/DLQ path, not be silently dropped after claim.
        IndexRequest req = parse(eventType, eventId, payload);

        boolean claimed = consumedEventService.claim(eventId, RagMqConstants.RAG_CONSUMER, eventType);
        if (!claimed) {
            log.info("Skipping duplicate rag event eventId={} type={}", eventId, eventType);
            return;
        }

        // Synchronous consumption: join the indexing future before ACKing so an indexing/embedding/
        // delete failure surfaces here. On failure we release the idempotent claim (so a retried
        // delivery is processed again) and rethrow → the common-mq retry/DLQ advice chain handles
        // it. The RagIndexRetryJob is the backstop if the consumer itself crashed mid-attempt.
        try {
            req.dispatch(ragIndexService).join();
        } catch (Exception e) {
            log.error("rag event processing failed eventId={} type={} — releasing claim for retry",
                    eventId, eventType, e);
            consumedEventService.release(eventId, RagMqConstants.RAG_CONSUMER);
            throw new AmqpConsumeException("Failed to process rag event " + eventType, e);
        }
    }

    /**
     * Lifecycle event path (task card F #4, #12): parse + validate the {@link RagLifecycleEvent},
     * claim it on the SAME {@code rag.consumed_events} ledger as the single-source events (so a
     * redelivered lifecycle event is not re-applied), then delegate to {@link RagLifecycleHandler}
     * for the version-guarded scope delete/reindex + (on purge) conversation cleanup. Same
     * release-and-rethrow-on-failure contract as the single-source path.
     */
    private void handleLifecycle(UUID eventId, String eventType, JsonNode payload) {
        RagLifecycleEvent event = parseLifecycle(eventId, eventType, payload);

        boolean claimed = consumedEventService.claim(eventId, RagMqConstants.RAG_CONSUMER, eventType);
        if (!claimed) {
            log.info("Skipping duplicate lifecycle event eventId={} type={}", eventId, eventType);
            return;
        }
        try {
            lifecycleHandler.handle(event);
        } catch (Exception e) {
            log.error("lifecycle event processing failed eventId={} type={} - releasing claim for retry",
                    eventId, eventType, e);
            consumedEventService.release(eventId, RagMqConstants.RAG_CONSUMER);
            throw new AmqpConsumeException("Failed to process lifecycle event " + eventType, e);
        }
    }

    private RagLifecycleEvent parseLifecycle(UUID eventId, String eventType, JsonNode payload) {
        if (payload == null) {
            throw new AmqpConsumeException("lifecycle event missing payload eventId=" + eventId, null);
        }
        UUID resourceId = uuid(payload, "resourceId");
        if (resourceId == null) {
            throw new AmqpConsumeException("lifecycle event missing resourceId eventId=" + eventId, null);
        }
        String resourceType = text(payload, "resourceType");
        String operation = text(payload, "operation");
        if (resourceType == null || operation == null) {
            throw new AmqpConsumeException("lifecycle event missing resourceType/operation eventId=" + eventId, null);
        }
        long lifecycleVersion = payload.has("lifecycleVersion") && payload.get("lifecycleVersion").canConvertToLong()
                ? payload.get("lifecycleVersion").asLong() : 0L;
        return new RagLifecycleEvent(
                eventId,
                resourceType,
                resourceId,
                uuid(payload, "workspaceId"),
                uuid(payload, "projectId"),
                uuid(payload, "parentId"),
                uuid(payload, "actorId"),
                operation,
                lifecycleVersion);
    }

    private IndexRequest parse(String eventType, UUID eventId, JsonNode payload) {
        if (payload == null) {
            throw new AmqpConsumeException("rag event missing payload eventId=" + eventId, null);
        }
        if (eventType == null) {
            throw new AmqpConsumeException("rag event missing eventType eventId=" + eventId, null);
        }
        return switch (eventType) {
            case RagMqConstants.RAG_ISSUE_INDEX -> parseIssueIndex(eventId, payload);
            case RagMqConstants.RAG_COMMENT_INDEX -> parseCommentIndex(eventId, payload);
            case RagMqConstants.RAG_DOCUMENT_INDEX -> parseDocumentIndex(eventId, payload);
            case RagMqConstants.RAG_ISSUE_DELETE -> parseDelete(eventId, payload, "issueId", RagSourceType.ISSUE);
            case RagMqConstants.RAG_COMMENT_DELETE -> parseDelete(eventId, payload, "commentId", RagSourceType.COMMENT);
            case RagMqConstants.RAG_DOCUMENT_DELETE -> parseDelete(eventId, payload, "documentId", RagSourceType.DOCUMENT);
            default -> throw new AmqpConsumeException(
                    "Ignoring unsupported rag eventType=" + eventType + " eventId=" + eventId, null);
        };
    }

    private static IndexRequest parseIssueIndex(UUID eventId, JsonNode payload) {
        UUID workspaceId = uuid(payload, "workspaceId");
        UUID projectId = uuid(payload, "projectId");
        UUID issueId = uuid(payload, "issueId");
        require(eventId, workspaceId, projectId, issueId);
        return (svc) -> svc.indexIssue(eventId, workspaceId, projectId, issueId);
    }

    private static IndexRequest parseCommentIndex(UUID eventId, JsonNode payload) {
        UUID workspaceId = uuid(payload, "workspaceId");
        UUID projectId = uuid(payload, "projectId");
        UUID commentId = uuid(payload, "commentId");
        UUID issueId = uuid(payload, "issueId");
        require(eventId, workspaceId, projectId, commentId, issueId);
        return (svc) -> svc.indexComment(eventId, workspaceId, projectId, commentId, issueId);
    }

    private static IndexRequest parseDocumentIndex(UUID eventId, JsonNode payload) {
        UUID workspaceId = uuid(payload, "workspaceId");
        UUID projectId = uuid(payload, "projectId");
        UUID documentId = uuid(payload, "documentId");
        String bucket = text(payload, "bucket");
        String objectKey = text(payload, "objectKey");
        String filename = text(payload, "title");
        String contentType = text(payload, "contentType");
        if (workspaceId == null || projectId == null || documentId == null
                || bucket == null || objectKey == null) {
            throw new AmqpConsumeException("rag.document.index missing required fields eventId=" + eventId, null);
        }
        return (svc) -> svc.indexDocument(eventId, workspaceId, projectId, documentId,
                bucket, objectKey, filename, contentType);
    }

    private static IndexRequest parseDelete(UUID eventId, JsonNode payload, String idField, RagSourceType type) {
        UUID workspaceId = uuid(payload, "workspaceId");
        UUID projectId = uuid(payload, "projectId");
        UUID sourceId = uuid(payload, idField);
        require(eventId, workspaceId, projectId, sourceId);
        return (svc) -> svc.deleteSource(eventId, workspaceId, projectId, type, sourceId);
    }

    private static void require(UUID eventId, UUID... ids) {
        for (UUID id : ids) {
            if (id == null) {
                throw new AmqpConsumeException("rag event missing required id field eventId=" + eventId, null);
            }
        }
    }

    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body,
                    new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse rag message envelope", e);
            throw new AmqpConsumeException("Unparseable rag message envelope", e);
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
        if (v == null || v.isNull()) {
            return null;
        }
        return v.asText();
    }

    /** Binds a parsed rag event to the matching {@link RagIndexService} method to run for it. */
    @FunctionalInterface
    private interface IndexRequest {
        java.util.concurrent.CompletableFuture<Void> dispatch(RagIndexService service);
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
