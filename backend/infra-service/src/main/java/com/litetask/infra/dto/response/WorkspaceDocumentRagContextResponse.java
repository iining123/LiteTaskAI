package com.litetask.infra.dto.response;

import java.util.List;
import java.util.UUID;

/**
 * Workspace-scope document storage context for RAG reindex (plan §10.3, blocking issue #3). Returned
 * by the internal {@code /internal/api/v1/rag/workspaces/{workspaceId}/documents/rag-context}
 * endpoint so ai-service can rebuild every project's Document vectors on {@code workspace.restored}
 * authorized once as the workspace OWNER/ADMIN, bypassing the per-project membership wall.
 *
 * <p>Each item carries its {@code projectId} so ai-service can group documents by project and reuse
 * the same per-project dispatch as the HTTP reindex path.
 */
public record WorkspaceDocumentRagContextResponse(List<Item> documents) {

    public record Item(
            UUID documentId,
            UUID projectId,
            String bucket,
            String objectKey,
            String filename,
            String contentType
    ) {
    }
}
