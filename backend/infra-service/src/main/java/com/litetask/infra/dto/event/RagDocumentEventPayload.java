package com.litetask.infra.dto.event;

import java.util.UUID;

/**
 * Payload for the {@code rag.document.index} event, enveloped by {@code EventEnvelope} and published
 * to {@code rag.exchange} so ai-service can download, chunk and embed the document.
 */
public record RagDocumentEventPayload(
        /** ID of the RAG document to index. */
        UUID documentId,
        /** ID of the underlying file asset holding the document content. */
        UUID fileAssetId,
        /** ID of the workspace containing the document. */
        UUID workspaceId,
        /** ID of the project containing the document. */
        UUID projectId,
        /** Title of the document. */
        String title,
        /** Storage bucket containing the document file. */
        String bucket,
        /** Object key of the document file within the bucket. */
        String objectKey,
        /** Content type of the document file. */
        String contentType,
        /** Size of the document file in bytes. */
        long sizeBytes,
        /** SHA-256 checksum of the document file. */
        String sha256,
        /** ID of the user who triggered the indexing. */
        UUID actorId
) {}
