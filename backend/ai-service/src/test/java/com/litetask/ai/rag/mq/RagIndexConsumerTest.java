package com.litetask.ai.rag.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.ai.rag.RagConsumedEventService;
import com.litetask.ai.rag.RagIndexService;
import com.litetask.ai.rag.RagSourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the RAG consumer: a duplicate eventId is skipped (idempotency), and each event type
 * routes to the correct {@link RagIndexService} method with the parsed payload fields.
 */
class RagIndexConsumerTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
    private RagConsumedEventService consumedEventService;
    private RagIndexService ragIndexService;
    private com.litetask.ai.rag.RagLifecycleHandler lifecycleHandler;
    private RagIndexConsumer consumer;

    @BeforeEach
    void setUp() {
        consumedEventService = mock(RagConsumedEventService.class);
        ragIndexService = mock(RagIndexService.class);
        lifecycleHandler = mock(com.litetask.ai.rag.RagLifecycleHandler.class);
        when(ragIndexService.indexIssue(any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexComment(any(), any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexDocument(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.deleteSource(any(), any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        consumer = new RagIndexConsumer(objectMapper, consumedEventService, ragIndexService, lifecycleHandler);
    }

    @Test
    void duplicateEventIdIsSkipped() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_ISSUE_INDEX)))
                .thenReturn(false);

        consumer.handle(message(eventId, RagMqConstants.RAG_ISSUE_INDEX, issuePayload()));

        verify(ragIndexService, never()).indexIssue(any(), any(), any(), any());
    }

    @Test
    void routesIssueIndex() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_ISSUE_INDEX)))
                .thenReturn(true);
        ObjectNode payload = issuePayload();

        consumer.handle(message(eventId, RagMqConstants.RAG_ISSUE_INDEX, payload));

        verify(ragIndexService, times(1)).indexIssue(eq(eventId), eq(UUID.fromString(payload.get("workspaceId").asText())),
                eq(UUID.fromString(payload.get("projectId").asText())), eq(UUID.fromString(payload.get("issueId").asText())));
    }

    @Test
    void routesCommentIndex() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_COMMENT_INDEX)))
                .thenReturn(true);
        ObjectNode payload = commentPayload();

        consumer.handle(message(eventId, RagMqConstants.RAG_COMMENT_INDEX, payload));

        verify(ragIndexService, times(1)).indexComment(eq(eventId),
                eq(UUID.fromString(payload.get("workspaceId").asText())),
                eq(UUID.fromString(payload.get("projectId").asText())),
                eq(UUID.fromString(payload.get("commentId").asText())),
                eq(UUID.fromString(payload.get("issueId").asText())));
    }

    @Test
    void routesDocumentIndex() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_DOCUMENT_INDEX)))
                .thenReturn(true);
        ObjectNode payload = documentPayload();

        consumer.handle(message(eventId, RagMqConstants.RAG_DOCUMENT_INDEX, payload));

        verify(ragIndexService, times(1)).indexDocument(eq(eventId),
                eq(UUID.fromString(payload.get("workspaceId").asText())),
                eq(UUID.fromString(payload.get("projectId").asText())),
                eq(UUID.fromString(payload.get("documentId").asText())),
                eq(payload.get("bucket").asText()),
                eq(payload.get("objectKey").asText()),
                eq(payload.get("title").asText()),
                eq(payload.get("contentType").asText()));
    }

    @Test
    void routesIssueDelete() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_ISSUE_DELETE)))
                .thenReturn(true);
        ObjectNode payload = issuePayload();

        consumer.handle(message(eventId, RagMqConstants.RAG_ISSUE_DELETE, payload));

        verify(ragIndexService, times(1)).deleteSource(eq(eventId),
                eq(UUID.fromString(payload.get("workspaceId").asText())),
                eq(UUID.fromString(payload.get("projectId").asText())),
                eq(RagSourceType.ISSUE),
                eq(UUID.fromString(payload.get("issueId").asText())));
    }

    @Test
    void routesDocumentDelete() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_DOCUMENT_DELETE)))
                .thenReturn(true);
        ObjectNode payload = documentPayload();

        consumer.handle(message(eventId, RagMqConstants.RAG_DOCUMENT_DELETE, payload));

        verify(ragIndexService, times(1)).deleteSource(eq(eventId),
                eq(UUID.fromString(payload.get("workspaceId").asText())),
                eq(UUID.fromString(payload.get("projectId").asText())),
                eq(RagSourceType.DOCUMENT),
                eq(UUID.fromString(payload.get("documentId").asText())));
    }

    @Test
    void missingRequiredFieldsRejectedBeforeClaim() {
        UUID eventId = UUID.randomUUID();
        ObjectNode payload = objectMapper.createObjectNode(); // no fields

        // A malformed message must throw (retry -> DLQ) and must NOT be claimed/silently dropped.
        assertThatThrownBy(() -> consumer.handle(message(eventId, RagMqConstants.RAG_ISSUE_INDEX, payload)))
                .isInstanceOf(RagIndexConsumer.AmqpConsumeException.class);

        verify(consumedEventService, never()).claim(any(), any(), any());
        verify(ragIndexService, never()).indexIssue(any(), any(), any(), any());
    }

    @Test
    void processingFailureReleasesClaimForRetry() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.RAG_ISSUE_INDEX)))
                .thenReturn(true);
        // Indexing fails (future completes exceptionally).
        when(ragIndexService.indexIssue(any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("embed down")));

        // Synchronous consumption surfaces the failure and releases the claim so a retried
        // delivery is processed again instead of being permanently skipped.
        assertThatThrownBy(() -> consumer.handle(message(eventId, RagMqConstants.RAG_ISSUE_INDEX, issuePayload())))
                .isInstanceOf(RagIndexConsumer.AmqpConsumeException.class);

        verify(consumedEventService).release(eq(eventId), eq(RagMqConstants.RAG_CONSUMER));
    }

    private Message message(UUID eventId, String eventType, JsonNode payload) {
        EventEnvelope<JsonNode> envelope = new EventEnvelope<>(eventId, eventType, java.time.LocalDateTime.now(), payload);
        try {
            byte[] body = objectMapper.writeValueAsBytes(envelope);
            return new Message(body);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private ObjectNode issuePayload() {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("issueId", UUID.randomUUID().toString());
        n.put("workspaceId", UUID.randomUUID().toString());
        n.put("projectId", UUID.randomUUID().toString());
        return n;
    }

    private ObjectNode commentPayload() {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("commentId", UUID.randomUUID().toString());
        n.put("issueId", UUID.randomUUID().toString());
        n.put("workspaceId", UUID.randomUUID().toString());
        n.put("projectId", UUID.randomUUID().toString());
        return n;
    }

    private ObjectNode documentPayload() {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("documentId", UUID.randomUUID().toString());
        n.put("workspaceId", UUID.randomUUID().toString());
        n.put("projectId", UUID.randomUUID().toString());
        n.put("bucket", "litetask-rag-documents");
        n.put("objectKey", "rag-documents/ws/proj/doc/spec.txt");
        n.put("title", "spec.txt");
        n.put("contentType", "text/plain");
        return n;
    }

    // --- lifecycle event routing (task card F #4) ---------------------------------

    @Test
    void routesLifecycleEventToHandler() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.ISSUE_DELETED)))
                .thenReturn(true);
        ObjectNode payload = lifecyclePayload("Issue", "DELETED", 2L);

        consumer.handle(message(eventId, RagMqConstants.ISSUE_DELETED, payload));

        com.litetask.ai.rag.RagLifecycleEvent captured = new com.litetask.ai.rag.RagLifecycleEvent(
                eventId,
                payload.get("resourceType").asText(),
                UUID.fromString(payload.get("resourceId").asText()),
                UUID.fromString(payload.get("workspaceId").asText()),
                UUID.fromString(payload.get("projectId").asText()),
                null,
                UUID.fromString(payload.get("actorId").asText()),
                payload.get("operation").asText(),
                payload.get("lifecycleVersion").asLong());
        verify(lifecycleHandler).handle(eq(captured));
        // A lifecycle event must NOT be misrouted to the single-source index path.
        verify(ragIndexService, never()).indexIssue(any(), any(), any(), any());
        verify(ragIndexService, never()).deleteSource(any(), any(), any(), any(), any());
    }

    @Test
    void duplicateLifecycleEventIsSkipped() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RagMqConstants.RAG_CONSUMER), eq(RagMqConstants.ISSUE_PURGED)))
                .thenReturn(false);

        consumer.handle(message(eventId, RagMqConstants.ISSUE_PURGED, lifecyclePayload("Issue", "PURGED", 3L)));

        verify(lifecycleHandler, never()).handle(any());
    }

    @Test
    void lifecycleEventMissingFieldsRejectedBeforeClaim() {
        UUID eventId = UUID.randomUUID();
        ObjectNode payload = objectMapper.createObjectNode(); // no resourceId
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        consumer.handle(message(eventId, RagMqConstants.ISSUE_DELETED, payload)))
                .isInstanceOf(RagIndexConsumer.AmqpConsumeException.class);
        // Malformed -> not claimed (goes to retry/DLQ instead of being silently dropped).
        verify(consumedEventService, never()).claim(any(), any(), any());
    }

    private ObjectNode lifecyclePayload(String resourceType, String operation, long version) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("resourceType", resourceType);
        n.put("resourceId", UUID.randomUUID().toString());
        n.put("workspaceId", UUID.randomUUID().toString());
        n.put("projectId", UUID.randomUUID().toString());
        n.put("actorId", UUID.randomUUID().toString());
        n.put("operation", operation);
        n.put("lifecycleVersion", version);
        return n;
    }
}
