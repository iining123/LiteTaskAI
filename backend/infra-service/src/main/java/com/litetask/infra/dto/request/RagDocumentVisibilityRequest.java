package com.litetask.infra.dto.request;

import java.util.List;
import java.util.UUID;

/**
 * Internal batch visibility check for RAG DOCUMENT sources (plan §10.4). ai-service sends the
 * document ids of its vector-search candidates; infra returns the subset whose
 * {@code project_documents} row is still active, so a soft-deleted document whose vector lingers
 * (the {@code rag.document.delete} MQ event is in flight) is dropped before reaching the prompt.
 */
public record RagDocumentVisibilityRequest(List<UUID> documentIds) {
}
