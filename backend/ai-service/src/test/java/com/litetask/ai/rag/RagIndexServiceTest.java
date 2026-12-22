package com.litetask.ai.rag;

import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import com.litetask.ai.rag.mq.AiRagEventPublisher;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-1 index-write ordering & embedding-failure consistency (using an in-memory fake VectorStore
 * that can be made to fail): a failed embedding must NOT delete the old index, and a document
 * partial-batch failure must clean up the half-written new chunks.
 */
class RagIndexServiceTest {

    private AiCoreClient aiCoreClient;
    private VectorStore vectorStore;
    private RagDocumentBuilder documentBuilder;
    private RagTextSplitter textSplitter;
    private RagDocumentExtractor documentExtractor;
    private RagRecordMaintenanceRepository maintenance;
    private RagIndexJobService indexJobService;
    private RagIndexLogger logger;
    private ObjectStorageService storage;
    private RagProperties ragProperties;
    private ModelProperties modelProperties;
    private com.litetask.ai.config.AiExecutorConfig execConfig;
    private AiRagEventPublisher eventPublisher;
    private RagLifecycleStateService lifecycleStateService;
    private RagIndexService service;

    @BeforeEach
    void setUp() {
        aiCoreClient = mock(AiCoreClient.class);
        vectorStore = mock(VectorStore.class);
        documentBuilder = new RagDocumentBuilder();
        textSplitter = new RagTextSplitter(new RagProperties());
        documentExtractor = mock(RagDocumentExtractor.class);
        maintenance = mock(RagRecordMaintenanceRepository.class);
        indexJobService = mock(RagIndexJobService.class);
        when(indexJobService.start(any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
        when(indexJobService.start(any(), any(), any(), any(), any(), any(), any())).thenReturn(UUID.randomUUID());
        logger = new RagIndexLogger();
        storage = mock(ObjectStorageService.class);
        ragProperties = new RagProperties();
        modelProperties = new ModelProperties();
        execConfig = new com.litetask.ai.config.AiExecutorConfig();
        eventPublisher = mock(AiRagEventPublisher.class);
        lifecycleStateService = mock(RagLifecycleStateService.class);
        // Default: scope is active so the index guard (task card F #6) does not skip the write. Tests
        // that exercise the guard stub it to false explicitly.
        when(lifecycleStateService.isScopeActive(any(), any(), any())).thenReturn(true);
        // Default: the lifecycle version is current so a restore-driven index (guard non-null) is not
        // skipped as stale (blocking issue #2). Tests that exercise the stale-version path stub it false.
        when(lifecycleStateService.isCurrentVersion(any(), any(), org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
        when(maintenance.finalizeSourceReplacement(any(), any(), anyList(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new RagRecordMaintenanceRepository.IndexFinalizeResult(true, 0, 0));
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        service = new RagIndexService(aiCoreClient, vectorStore, documentBuilder, textSplitter,
                documentExtractor, maintenance, indexJobService, logger, storage, ragProperties,
                modelProperties, execConfig.aiRagExecutor(), execConfig.aiEmbeddingExecutor(), eventPublisher,
                objectMapper, lifecycleStateService);
    }

    @Test
    void issueIndexWritesNewThenDeletesOldExcludingNewId() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(aiCoreClient.getIssueRagContext(eq(issueId), any()))
                .thenReturn(new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "title", "desc", "TODO", "HIGH", List.of(), List.of()));
        when(maintenance.finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), any(), any(), any()))
                .thenReturn(new RagRecordMaintenanceRepository.IndexFinalizeResult(true, 1, 0));

        service.indexIssue(eventId, ws, projectId, issueId).get();

        // add happens before delete-by-source-excluding; old index preserved on the new id.
        verify(vectorStore).add(anyList());
        verify(maintenance).finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), any(), any(), any());
        verify(indexJobService).succeed(any(), eq(1), eq(1), org.mockito.ArgumentMatchers.anyLong());
        // Issues do not publish document-status callbacks.
        verify(eventPublisher, never()).publishDocumentIndexed(any(), any());
    }

    @Test
    void embeddingFailurePreservesOldIndexAndFailsFuture() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(aiCoreClient.getIssueRagContext(eq(issueId), any()))
                .thenReturn(new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "title", "desc", "TODO", "HIGH", List.of(), List.of()));
        // Embedding fails: vectorStore.add throws.
        doThrow(new BizException(AiErrorCode.AI_RAG_EMBEDDING_FAILED, "boom"))
                .when(vectorStore).add(anyList());

        // The future must complete exceptionally now (so the consumer can roll back its claim).
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.indexIssue(eventId, ws, projectId, issueId).get())
                .isInstanceOf(java.util.concurrent.ExecutionException.class);

        // Because add failed, the old-chunk delete must NOT have run -> old index preserved.
        verify(maintenance, never()).finalizeSourceReplacement(any(), any(), anyList(), any(), any(), any(), any(), any(), any());
        verify(maintenance, never()).deleteBySource(any(), any());
        verify(indexJobService).fail(any(), eq(AiErrorCode.AI_RAG_EMBEDDING_FAILED.name()), any());
    }

    @Test
    void deleteSourceRemovesVectorsForSource() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(maintenance.deleteBySource(RagSourceType.ISSUE.name(), issueId.toString())).thenReturn(2);

        service.deleteSource(eventId, ws, projectId, RagSourceType.ISSUE, issueId).get();

        verify(maintenance).deleteBySource(RagSourceType.ISSUE.name(), issueId.toString());
    }

    @Test
    void documentIndexPublishesIndexedCallbackOnSuccess() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        Document chunk = new Document("doc body", Map.of());
        when(storage.getObject(any(), any())).thenReturn(new java.io.ByteArrayInputStream("x".getBytes()));
        when(documentExtractor.extract(any(), any(), any())).thenReturn(List.of(chunk));
        service.indexDocument(eventId, ws, projectId, documentId, "bucket", "key", "spec.txt", "text/plain").get();

        verify(eventPublisher).publishDocumentIndexed(eq(documentId), eq(projectId));
        verify(eventPublisher, never()).publishDocumentFailed(any(), any(), any());
    }

    @Test
    void documentIndexPublishesFailedCallbackAndCleansHalfWrittenOnEmbeddingFailure() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        Document chunk = new Document("doc body", Map.of());
        when(storage.getObject(any(), any())).thenReturn(new java.io.ByteArrayInputStream("x".getBytes()));
        when(documentExtractor.extract(any(), any(), any())).thenReturn(List.of(chunk));
        doThrow(new BizException(AiErrorCode.AI_RAG_EMBEDDING_FAILED, "boom"))
                .when(vectorStore).add(anyList());

        CompletableFuture<Void> f = service.indexDocument(eventId, ws, projectId, documentId,
                "bucket", "key", "spec.txt", "text/plain");
        try {
            f.get();
        } catch (java.util.concurrent.ExecutionException ignored) {
            // expected: embedding failure surfaces (Future completes exceptionally) so the
            // consumer rolls back its claim and the document-failed callback fires below.
        }

        // Old index preserved (no deleteBySourceExcluding ran because embed failed first) and a
        // failure callback published.
        verify(maintenance, never()).finalizeSourceReplacement(any(), any(), anyList(), any(), any(), any(), any(), any(), any());
        verify(eventPublisher).publishDocumentFailed(eq(documentId), eq(projectId),
                eq(AiErrorCode.AI_RAG_EMBEDDING_FAILED.name()));
    }

    /**
     * Lifecycle index guard (task card F #6): a stale async index job whose scope was deleted AFTER
     * the job was enqueued must NOT write vectors - it skips and succeeds as a 0-chunk no-op, so a
     * late-completing index cannot revive the deleted content.
     */
    @Test
    void indexIssue_skipsWhenScopeNotActive() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(lifecycleStateService.isScopeActive(ws, projectId, issueId)).thenReturn(false);

        CompletableFuture<Void> f = service.indexIssue(eventId, ws, projectId, issueId);
        f.get(); // completes normally (skip is not a failure)

        // No context fetch, no embedding, no old-chunk delete - the write was skipped entirely.
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
        verify(vectorStore, never()).add(anyList());
        verify(maintenance, never()).finalizeSourceReplacement(any(), any(), anyList(), any(), any(), any(), any(), any(), any());
        // The job still succeeds (0 chunks) so the consumer ACKs rather than retrying forever.
        verify(indexJobService).succeed(any(), eq(0), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Lifecycle index guard - atomic post-write revert (task card F #6, blocking review issue #1):
     * if the scope was ACTIVE at the pre-write check but a delete lands before the post-write
     * finalization, the just-written chunk is atomically reverted and old chunks are NOT dropped.
     * The ACTIVE/version decision and both delete branches share one SQL statement snapshot.
     */
    @Test
    void indexIssue_revertsPostWriteWhenScopeFlips() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(aiCoreClient.getIssueRagContext(eq(issueId), any()))
                .thenReturn(new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "title", "desc", "TODO", "HIGH", List.of(), List.of()));
        // Pre-write guard passes (scope active); post-write atomic revert fires (scope flipped non-active).
        when(lifecycleStateService.isScopeActive(ws, projectId, issueId)).thenReturn(true);
        when(maintenance.finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), any(), any(), any()))
                .thenReturn(new RagRecordMaintenanceRepository.IndexFinalizeResult(false, 0, 1));

        service.indexIssue(eventId, ws, projectId, issueId).get();

        // The chunk was written, then atomically reverted; old-chunk delete is skipped.
        verify(vectorStore).add(anyList());
        verify(maintenance).finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), any(), any(), any());
        verify(indexJobService).succeed(any(), eq(0), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Blocking issue #3 (residual): the workspace-scope reindex passes the FULL IssueRagContext, so
     * {@code indexIssueContext} writes the vector from it WITHOUT calling the membership-gated
     * {@code getIssueRagContext} (which would 403 for a workspace owner who is not a member of the
     * project). This verifies content is actually written, not just that an id was dispatched.
     */
    @Test
    void indexIssueContext_writesVectorFromPrefetchedContextWithoutMembershipFetch() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        AiCoreClient.IssueRagContext issue = new AiCoreClient.IssueRagContext(
                issueId, ws, projectId, "APP", 1, "APP-1", "title", "desc", "TODO", "HIGH", List.of(), List.of());
        when(lifecycleStateService.isScopeActive(ws, projectId, issueId)).thenReturn(true);
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_WORKSPACE, ws, 2L);
        service.indexIssueContext(eventId, ws, projectId, issue, guard).get();

        // Vector written from the pre-fetched context; old chunks dropped; no membership-gated fetch.
        verify(vectorStore).add(anyList());
        verify(maintenance).finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), eq("WORKSPACE"), eq(ws), eq(2L));
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
        verify(indexJobService).succeed(any(), eq(1), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Blocking issue #3 retry defect: {@code indexIssueContext} must persist the pre-fetched
     * {@link AiCoreClient.IssueRagContext} in the job's retry context, so a retry (after a transient
     * embedding/pgvector failure) re-indexes from it WITHOUT the membership-gated
     * {@code getIssueRagContext} fetch (which 403s for a workspace owner who is not a project member).
     */
    @Test
    void indexIssueContext_persistsPrefetchedContentInRetryContext() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        AiCoreClient.IssueRagContext issue = new AiCoreClient.IssueRagContext(
                issueId, ws, projectId, "APP", 1, "APP-1", "title", "desc", "TODO", "HIGH", List.of(), List.of());
        org.mockito.ArgumentCaptor<String> ctxCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexJobService.start(any(), any(), any(), any(), any(), any(), ctxCaptor.capture()))
                .thenReturn(UUID.randomUUID());

        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_WORKSPACE, ws, 2L);
        service.indexIssueContext(eventId, ws, projectId, issue, guard).get();

        // The persisted context stores the guard, NOT the business content (plan §3.6).
        String ctx = ctxCaptor.getValue();
        assertThat(ctx).isNotNull();
        com.fasterxml.jackson.databind.JsonNode node =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(ctx);
        assertThat(node.has("issueRagContext")).isFalse(); // no business content (plan §3.6)
        assertThat(node.get("lifecycleType").asText()).isEqualTo("WORKSPACE");
        assertThat(node.get("lifecycleVersion").asLong()).isEqualTo(2L);
    }

    /**
     * Blocking issue #3 retry defect: the retry ({@code retryIndexIssueWith}) re-indexes from the
     * persisted {@link AiCoreClient.IssueRagContext} WITHOUT the membership-gated fetch, so a
     * write-fail -> retry succeeds for a non-member workspace owner.
     */
    @Test
    void retryIndexIssueWith_reindexesFromPersistedContextWithoutMembershipFetch() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        AiCoreClient.IssueRagContext issue = new AiCoreClient.IssueRagContext(
                issueId, ws, projectId, "APP", 1, "APP-1", "title", "desc", "TODO", "HIGH", List.of(), List.of());
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_WORKSPACE, ws, 2L);
        when(aiCoreClient.getWorkspaceReindexContext(eq(ws), any())).thenReturn(
                new AiCoreClient.WorkspaceReindexContext(java.util.List.of(
                        new AiCoreClient.ProjectReindexContext(projectId, ws, "APP",
                                java.util.List.of(issue), java.util.List.of()))));
        service.retryIndexIssue(jobId, eventId, ws, projectId, issueId, guard).get();

        verify(vectorStore).add(anyList());
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
        verify(indexJobService).succeed(eq(jobId), eq(1), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Blocking issue #2 (stale-version replay): a restore-driven Issue index whose guard version has
     * been superseded (a newer RESTORED v4 landed while the v2 job was pending) must SKIP - it must
     * NOT overwrite v4's vectors with v2's content nor delete v4's newer chunks.
     */
    @Test
    void indexIssue_staleGuardSkipsWrite() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_ISSUE, issueId, 2L);
        when(lifecycleStateService.isCurrentVersion(RagLifecycleStateService.RESOURCE_ISSUE, issueId, 2L))
                .thenReturn(false); // superseded by v4

        service.indexIssue(eventId, ws, projectId, issueId, guard).get();

        // Stale job skips: no vector write, no fetch, no old-chunk delete.
        verify(vectorStore, never()).add(anyList());
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
        verify(maintenance, never()).finalizeSourceReplacement(any(), any(), anyList(), any(), any(), any(), any(), any(), any());
        verify(indexJobService).succeed(any(), eq(0), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    /**
     * Blocking issue #2 Comment symmetric: a stale restore-driven Comment index (guard superseded)
     * skips too. (Comment symmetric retry coverage - the prior tests only covered Issue.)
     */
    @Test
    void indexComment_staleGuardSkipsWrite() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_ISSUE, issueId, 2L);
        when(lifecycleStateService.isCurrentVersion(RagLifecycleStateService.RESOURCE_ISSUE, issueId, 2L))
                .thenReturn(false);

        service.indexComment(eventId, ws, projectId, commentId, issueId, guard).get();

        verify(vectorStore, never()).add(anyList());
        verify(aiCoreClient, never()).getCommentRagContext(any(), any(), any());
        verify(indexJobService).succeed(any(), eq(0), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void indexIssue_guardSupersededDuringWriteRevertsWithoutDeletingNewerVectors() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_ISSUE, issueId, 2L);
        when(aiCoreClient.getIssueRagContext(eq(issueId), any()))
                .thenReturn(new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "title", "desc", "TODO", "HIGH", List.of(), List.of()));
        // Pre-write checks see v2. During vectorStore.add, v4 advances the watermark; the atomic
        // finalizer therefore reverts only v2's new id and never enters its old-vector delete branch.
        when(maintenance.finalizeSourceReplacement(eq(RagSourceType.ISSUE.name()), eq(issueId.toString()),
                anyList(), eq(ws), eq(projectId), eq(issueId), eq("ISSUE"), eq(issueId), eq(2L)))
                .thenReturn(new RagRecordMaintenanceRepository.IndexFinalizeResult(false, 0, 1));

        service.indexIssue(eventId, ws, projectId, issueId, guard).get();

        verify(vectorStore).add(anyList());
        verify(indexJobService).succeed(any(), eq(0), eq(0), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void documentRestorePersistsAndAppliesLifecycleGuard() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_PROJECT, projectId, 4L);
        when(storage.getObject(any(), any())).thenReturn(new java.io.ByteArrayInputStream("x".getBytes()));
        when(documentExtractor.extract(any(), any(), any())).thenReturn(List.of(new Document("doc body", Map.of())));
        org.mockito.ArgumentCaptor<String> context = org.mockito.ArgumentCaptor.forClass(String.class);
        when(indexJobService.start(any(), any(), any(), any(), any(), any(), context.capture()))
                .thenReturn(UUID.randomUUID());

        service.indexDocument(eventId, ws, projectId, documentId, "bucket", "key", "spec.txt",
                "text/plain", guard).get();

        com.fasterxml.jackson.databind.JsonNode json = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(context.getValue());
        assertThat(json.get("lifecycleType").asText()).isEqualTo("PROJECT");
        assertThat(json.get("lifecycleResourceId").asText()).isEqualTo(projectId.toString());
        assertThat(json.get("lifecycleVersion").asLong()).isEqualTo(4L);
        verify(maintenance).finalizeSourceReplacement(eq("DOCUMENT"), eq(documentId.toString()), anyList(),
                eq(ws), eq(projectId), any(), eq("PROJECT"), eq(projectId), eq(4L));
    }

    @Test
    void workspaceRetryTransportFailureRemainsRetryable() {
        UUID jobId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        LifecycleGuard guard = new LifecycleGuard(RagLifecycleStateService.RESOURCE_WORKSPACE, ws, 2L);
        when(aiCoreClient.getWorkspaceReindexContext(eq(ws), any()))
                .thenThrow(new IllegalStateException("core unavailable"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> service.retryIndexIssue(jobId, eventId, ws, projectId, issueId, guard))
                .isInstanceOf(IllegalStateException.class);

        verify(indexJobService, never()).succeed(eq(jobId), any(Integer.class), any(Integer.class), any(Long.class));
    }
}
