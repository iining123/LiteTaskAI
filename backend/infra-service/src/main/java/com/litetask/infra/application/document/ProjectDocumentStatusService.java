package com.litetask.infra.application.document;

import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.config.RabbitMQConfig;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.domain.file.ProjectDocumentStatus;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Flips {@code project_documents.status} PENDING → INDEXED / FAILED in response to ai-service's
 * {@code rag.document.indexed} / {@code rag.document.failed} callbacks, so the upload UI can show
 * real indexing outcome instead of a perpetual PENDING. Idempotent via the {@code consumed_events}
 * ledger so a redelivered callback never double-applies.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectDocumentStatusService {

    private final ProjectDocumentMapper projectDocumentMapper;
    private final ConsumedEventService consumedEventService;

    /**
     * Marks a project document {@code INDEXED} on ai-service's {@code rag.document.indexed} callback.
     * Claims the event in the {@code consumed_events} ledger first so a redelivered callback is
     * skipped; a missing or soft-deleted document is ignored.
     *
     * @param eventId    the idempotency key claimed from the consumed-events ledger
     * @param documentId the project document that finished indexing
     */
    @Transactional
    public void markIndexed(UUID eventId, UUID documentId) {
        if (!consumedEventService.claim(eventId, RabbitMQConfig.RAG_DOCUMENT_CONSUMER, RabbitMQConfig.RAG_DOCUMENT_INDEXED)) {
            log.info("Skipping duplicate rag.document.indexed eventId={} documentId={}", eventId, documentId);
            return;
        }
        updateStatus(documentId, ProjectDocumentStatus.INDEXED, null);
    }

    /**
     * Marks a project document {@code FAILED} on ai-service's {@code rag.document.failed} callback,
     * recording the ai-service error code. Claims the event in the {@code consumed_events} ledger
     * first so a redelivered callback is skipped; a missing or soft-deleted document is ignored.
     *
     * @param eventId    the idempotency key claimed from the consumed-events ledger
     * @param documentId the project document whose indexing failed
     * @param errorCode  ai-service supplied failure reason
     */
    @Transactional
    public void markFailed(UUID eventId, UUID documentId, String errorCode) {
        if (!consumedEventService.claim(eventId, RabbitMQConfig.RAG_DOCUMENT_CONSUMER, RabbitMQConfig.RAG_DOCUMENT_FAILED)) {
            log.info("Skipping duplicate rag.document.failed eventId={} documentId={}", eventId, documentId);
            return;
        }
        updateStatus(documentId, ProjectDocumentStatus.FAILED, errorCode);
    }

    private void updateStatus(UUID documentId, ProjectDocumentStatus status, String errorCode) {
        ProjectDocumentEntity doc = projectDocumentMapper.selectById(documentId);
        if (doc == null || Boolean.TRUE.equals(doc.getDeleted())) {
            log.warn("rag document status callback for missing/deleted documentId={}", documentId);
            return;
        }
        doc.setStatus(status.name());
        doc.setIndexedAt(LocalDateTime.now());
        projectDocumentMapper.updateById(doc);
        log.info("project_documents status -> {} documentId={} errorCode={}", status, documentId, errorCode);
    }
}
