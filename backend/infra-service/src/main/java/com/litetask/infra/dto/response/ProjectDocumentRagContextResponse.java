package com.litetask.infra.dto.response;

import java.util.UUID;

/**
 * Minimal document context ai-service needs to (re)index a Project Document: where the bytes live
 * in object storage plus the filename/contentType for extraction. Exposed via the rag-context
 * list endpoint so ai-service reindex can rebuild the Document index without ai-service holding
 * any storage metadata of its own.
 */
public record ProjectDocumentRagContextResponse(
        UUID documentId,
        String bucket,
        String objectKey,
        String filename,
        String contentType
) {}
