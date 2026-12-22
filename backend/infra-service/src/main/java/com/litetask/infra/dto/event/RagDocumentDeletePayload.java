package com.litetask.infra.dto.event;

import java.util.UUID;

/**
 * Payload for the {@code rag.document.delete} event, enveloped by {@code EventEnvelope} and
 * published to {@code rag.exchange} so ai-service can drop the document's chunks from
 * {@code rag_records}.
 */
public record RagDocumentDeletePayload(
        /** ID of the RAG document being deleted. */
        UUID documentId,
        /** ID of the workspace containing the document. */
        UUID workspaceId,
        /** ID of the project containing the document. */
        UUID projectId,
        /** ID of the user who triggered the deletion. */
        UUID actorId
) {}
