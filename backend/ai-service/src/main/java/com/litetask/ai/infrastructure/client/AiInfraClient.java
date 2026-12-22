package com.litetask.ai.infrastructure.client;

import java.util.List;
import java.util.UUID;

/**
 * Cross-service client that ai-service uses to talk to infra-service for RAG document reindex.
 * <p>
 * ai-service never holds storage metadata of its own; to (re)index Project Documents it needs the
 * bucket/objectKey/filename/contentType that only infra-service knows. This client fetches that
 * context per project. The implementation is swappable (RestClient in prod, mock in tests / dev).
 */
public interface AiInfraClient {

    /**
     * List the storage context for every non-deleted project document. Returns an empty list on
     * any failure (fail-closed) so a reindex simply skips documents rather than erroring the whole
     * project reindex.
     */
    List<DocumentRagContext> listProjectDocumentContext(UUID projectId, UUID userId);

    /**
     * List the storage context for every non-deleted project document in the workspace, in one batch
     * (plan §10.3, blocking issue #3). Used by the {@code workspace.restored} reindex to rebuild ALL
     * projects' Document vectors authorized as the workspace OWNER/ADMIN (the restorer), bypassing
     * the per-project membership wall. Returns an empty list on any failure (fail-closed).
     */
    java.util.List<WorkspaceDocumentRagContext> listWorkspaceDocumentContext(UUID workspaceId, UUID userId);

    /**
     * Batch-check which of the given document ids are still visible (active) in infra (plan §10.4).
     * Returns the set of visible document ids; ai-service drops any DOCUMENT vector candidate whose
     * id is NOT in the set. Fail-closed: empty set on any error.
     */
    java.util.Set<UUID> checkDocumentVisibility(java.util.List<UUID> documentIds, UUID userId);

    /** Storage context for one project document, used to (re)index it. */
    record DocumentRagContext(
            UUID documentId,
            String bucket,
            String objectKey,
            String filename,
            String contentType
    ) {
    }

    /** Workspace-scope document storage context (carries {@code projectId} so ai-service groups by project). */
    record WorkspaceDocumentRagContext(
            UUID documentId,
            UUID projectId,
            String bucket,
            String objectKey,
            String filename,
            String contentType
    ) {
    }
}
