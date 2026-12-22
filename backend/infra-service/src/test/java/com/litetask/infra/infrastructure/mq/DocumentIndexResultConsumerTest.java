package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.application.document.ProjectDocumentStatusService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.file.ProjectDocumentStatus;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.mockito.ArgumentCaptor;

/**
 * P0 status-callback: ai-service publishes rag.document.indexed / rag.document.failed and infra
 * flips project_documents.status PENDING -> INDEXED / FAILED. Idempotent via consumed_events.
 */
class DocumentIndexResultConsumerTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
    private ProjectDocumentMapper projectDocumentMapper;
    private ConsumedEventService consumedEventService;
    private ProjectDocumentStatusService statusService;
    private DocumentIndexResultConsumer consumer;

    @BeforeEach
    void setUp() {
        projectDocumentMapper = mock(ProjectDocumentMapper.class);
        consumedEventService = mock(ConsumedEventService.class);
        statusService = new ProjectDocumentStatusService(projectDocumentMapper, consumedEventService);
        consumer = new DocumentIndexResultConsumer(objectMapper, statusService);
    }

    @Test
    void indexedUpdatesStatusToIndexed() {
        UUID eventId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RabbitMQConfig.RAG_DOCUMENT_CONSUMER),
                eq(RabbitMQConfig.RAG_DOCUMENT_INDEXED))).thenReturn(true);
        ProjectDocumentEntity doc = pendingDoc(documentId);
        when(projectDocumentMapper.selectById(documentId)).thenReturn(doc);

        consumer.handle(message(eventId, RabbitMQConfig.RAG_DOCUMENT_INDEXED, documentId, null));

        ArgumentCaptor<ProjectDocumentEntity> captor = ArgumentCaptor.forClass(ProjectDocumentEntity.class);
        verify(projectDocumentMapper).updateById(captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getStatus()).isEqualTo(ProjectDocumentStatus.INDEXED.name());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getIndexedAt()).isNotNull();
    }

    @Test
    void failedUpdatesStatusToFailed() {
        UUID eventId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(RabbitMQConfig.RAG_DOCUMENT_CONSUMER),
                eq(RabbitMQConfig.RAG_DOCUMENT_FAILED))).thenReturn(true);
        ProjectDocumentEntity doc = pendingDoc(documentId);
        when(projectDocumentMapper.selectById(documentId)).thenReturn(doc);

        consumer.handle(message(eventId, RabbitMQConfig.RAG_DOCUMENT_FAILED, documentId, "AI_RAG_EMBEDDING_FAILED"));

        ArgumentCaptor<ProjectDocumentEntity> captor = ArgumentCaptor.forClass(ProjectDocumentEntity.class);
        verify(projectDocumentMapper).updateById(captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getStatus()).isEqualTo(ProjectDocumentStatus.FAILED.name());
    }

    @Test
    void duplicateCallbackSkipsStatusUpdate() {
        UUID eventId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        when(consumedEventService.claim(any(), any(), any())).thenReturn(false);

        consumer.handle(message(eventId, RabbitMQConfig.RAG_DOCUMENT_INDEXED, documentId, null));

        verify(projectDocumentMapper, never()).updateById(any(ProjectDocumentEntity.class));
    }

    private ProjectDocumentEntity pendingDoc(UUID documentId) {
        ProjectDocumentEntity doc = new ProjectDocumentEntity();
        doc.setId(documentId);
        doc.setStatus(ProjectDocumentStatus.PENDING.name());
        doc.setDeleted(false);
        return doc;
    }

    private Message message(UUID eventId, String eventType, UUID documentId, String errorCode) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("documentId", documentId.toString());
        payload.put("projectId", UUID.randomUUID().toString());
        payload.put("status", "INDEXED");
        if (errorCode != null) {
            payload.put("errorCode", errorCode);
        }
        EventEnvelope<JsonNode> envelope = new EventEnvelope<>(eventId, eventType, LocalDateTime.now(), payload);
        try {
            return new Message(objectMapper.writeValueAsBytes(envelope));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
