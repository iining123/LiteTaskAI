package com.litetask.ai.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.config.AiExecutorConfig;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import com.litetask.ai.rag.mq.AiRagEventPublisher;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Core RAG indexing orchestration. Each {@code indexXxx} method runs on the
 * {@link AiExecutorConfig#AI_RAG_EXECUTOR} (MDC-decorated) so traceId / eventId propagate from
 * the MQ consumer into the async indexing pipeline. Document embedding batches fan out onto
 * {@link AiExecutorConfig#AI_EMBEDDING_EXECUTOR}.
 *
 * <p>Embedding + persistence go exclusively through Spring AI's {@link VectorStore#add}, which
 * calls the configured {@link org.springframework.ai.embedding.EmbeddingModel} internally — we
 * never hand-roll an embedding client or pgvector similarity SQL.
 */
@Slf4j
@Service
public class RagIndexService {

    private final AiCoreClient aiCoreClient;
    private final VectorStore vectorStore;
    private final RagDocumentBuilder documentBuilder;
    private final RagTextSplitter textSplitter;
    private final RagDocumentExtractor documentExtractor;
    private final RagRecordMaintenanceRepository maintenanceRepository;
    private final RagIndexJobService indexJobService;
    private final RagIndexLogger ragIndexLogger;
    private final ObjectStorageService objectStorageService;
    private final RagProperties ragProperties;
    private final ModelProperties modelProperties;
    private final ThreadPoolTaskExecutor ragExecutor;
    private final ThreadPoolTaskExecutor embeddingExecutor;
    private final AiRagEventPublisher ragEventPublisher;
    private final ObjectMapper objectMapper;
    private final RagLifecycleStateService lifecycleStateService;

    /**
     * Hand-written so {@link Qualifier} reaches the constructor parameters — Lombok's
     * {@code @RequiredArgsConstructor} does not copy field-level annotations, which breaks bean
     * selection across the four ai-* {@link ThreadPoolTaskExecutor} beans.
     */
    public RagIndexService(AiCoreClient aiCoreClient,
                           VectorStore vectorStore,
                           RagDocumentBuilder documentBuilder,
                           RagTextSplitter textSplitter,
                           RagDocumentExtractor documentExtractor,
                           RagRecordMaintenanceRepository maintenanceRepository,
                           RagIndexJobService indexJobService,
                           RagIndexLogger ragIndexLogger,
                           ObjectStorageService objectStorageService,
                           RagProperties ragProperties,
                           ModelProperties modelProperties,
                           @Qualifier(AiExecutorConfig.AI_RAG_EXECUTOR) ThreadPoolTaskExecutor ragExecutor,
                           @Qualifier(AiExecutorConfig.AI_EMBEDDING_EXECUTOR) ThreadPoolTaskExecutor embeddingExecutor,
                           AiRagEventPublisher ragEventPublisher,
                           ObjectMapper objectMapper,
                           RagLifecycleStateService lifecycleStateService) {
        this.aiCoreClient = aiCoreClient;
        this.vectorStore = vectorStore;
        this.documentBuilder = documentBuilder;
        this.textSplitter = textSplitter;
        this.documentExtractor = documentExtractor;
        this.maintenanceRepository = maintenanceRepository;
        this.indexJobService = indexJobService;
        this.ragIndexLogger = ragIndexLogger;
        this.objectStorageService = objectStorageService;
        this.ragProperties = ragProperties;
        this.modelProperties = modelProperties;
        this.ragExecutor = ragExecutor;
        this.embeddingExecutor = embeddingExecutor;
        this.ragEventPublisher = ragEventPublisher;
        this.objectMapper = objectMapper;
        this.lifecycleStateService = lifecycleStateService;
    }

    /**
     * Index (or re-index) a single Issue as one whole structured document. Returns a
     * CompletableFuture that completes <em>exceptionally</em> on failure so the MQ consumer can
     * roll back its idempotent claim and let RabbitMQ retry/DLQ, and so {@link RagReindexService}
     * counts the real outcome.
     *
     * <p>Write order: add the new document FIRST, then delete the source's old chunks excluding
     * the new id. If {@link VectorStore#add} fails (embedding/insert error) the previous index is
     * untouched — embedding failure no longer destroys the working index.
     */
    public CompletableFuture<Void> indexIssue(UUID eventId, UUID workspaceId, UUID projectId, UUID issueId) {
        // Persist the actor (from MDC) into the retry context so the scheduled compensator can
        // restore it as MDC userId — without it, a DLQ/compensator retry runs with a null actor
        // and the AiCoreClient callback into core-service NPEs on userId.toString().
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.ISSUE, issueId,
                RagIndexJobService.JOB_INDEX, retryContext(issueContextMap(actorUserId(), null)));
        return runIndexIssue(jobId, eventId, workspaceId, projectId, issueId, null, null);
    }

    /**
     * Restore-driven Issue index (plan §10.3, blocking issue #2): carries the {@link LifecycleGuard}
     * so the pre-write guard skips a stale reindex (a newer lifecycle event superseded) instead of
     * overwriting newer vectors. Null guard for the HTTP/MQ path. The guard (NOT the issue content)
     * is persisted in the job retry context (plan §3.6).
     */
    public CompletableFuture<Void> indexIssue(UUID eventId, UUID workspaceId, UUID projectId, UUID issueId,
                                              LifecycleGuard guard) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.ISSUE, issueId,
                RagIndexJobService.JOB_INDEX, retryContext(issueContextMap(actorUserId(), guard)));
        return runIndexIssue(jobId, eventId, workspaceId, projectId, issueId, null, guard);
    }

    /**
     * Index an Issue from a PRE-FETCHED {@link AiCoreClient.IssueRagContext} (no per-issue detail
     * fetch). Used by the workspace-scope reindex (blocking issue #3): the bulk reindex context
     * already carries the full issue content authorized as workspace OWNER/ADMIN, so this skips the
     * membership-gated {@code getIssueRagContext} call that would 403 for a workspace owner who is
     * not a member of every project. Only the {@link LifecycleGuard} (WORKSPACE version) is persisted
     * in the job context - NOT the content (plan §3.6); a retry re-fetches it.
     */
    public CompletableFuture<Void> indexIssueContext(UUID eventId, UUID workspaceId, UUID projectId,
                                                      AiCoreClient.IssueRagContext issue, LifecycleGuard guard) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.ISSUE, issue.issueId(),
                RagIndexJobService.JOB_INDEX, retryContext(issueContextMap(actorUserId(), guard)));
        return runIndexIssue(jobId, eventId, workspaceId, projectId, issue.issueId(), issue, guard);
    }

    /**
     * Retry entry point: re-runs the Issue index against an existing job row (no new row). For a
     * workspace-restore job ({@code guard.type == WORKSPACE}), the content is re-fetched via the bulk
     * workspace context (workspace-admin authorized) - the job stores only ids (plan §3.6), not the
     * content. For other paths the membership-gated fetch is used. The guard is re-checked inside
     * {@link #runIndexIssue} so a stale version skips (blocking issue #2).
     */
    CompletableFuture<Void> retryIndexIssue(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                             UUID issueId, LifecycleGuard guard) {
        if (guard != null && RagLifecycleStateService.RESOURCE_WORKSPACE.equals(guard.type())) {
            AiCoreClient.IssueRagContext issue = findIssueInWorkspaceContext(workspaceId, issueId);
            if (issue == null) {
                indexJobService.succeed(jobId, 0, 0, 0);
                return CompletableFuture.completedFuture(null);
            }
            return runIndexIssue(jobId, eventId, workspaceId, projectId, issueId, issue, guard);
        }
        return runIndexIssue(jobId, eventId, workspaceId, projectId, issueId, null, guard);
    }

    /** Finds an issue's RAG context in the bulk workspace context (workspace-admin re-fetch on retry). */
    private AiCoreClient.IssueRagContext findIssueInWorkspaceContext(UUID workspaceId, UUID issueId) {
        AiCoreClient.WorkspaceReindexContext ctx = aiCoreClient.getWorkspaceReindexContext(workspaceId, actorUserId());
        if (ctx == null || ctx.projects() == null) {
            return null;
        }
        return ctx.projects().stream()
                .flatMap(p -> p.issues().stream())
                .filter(i -> issueId.equals(i.issueId()))
                .findFirst().orElse(null);
    }

    private CompletableFuture<Void> runIndexIssue(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                                   UUID issueId, AiCoreClient.IssueRagContext prefetched,
                                                   LifecycleGuard guard) {
        return runAsync(() -> {
            long start = System.nanoTime();
            ragIndexLogger.indexStart(eventId, workspaceId, projectId, RagSourceType.ISSUE, issueId, null, 0);
            try {
                // Lifecycle guard (task card F #6, blocking issue #2): refuse to write if the scope is
                // not active OR a newer lifecycle event has superseded this reindex's version (a stale
                // RESTORED v2 retrying after RESTORED v4 must not overwrite v4's vectors).
                if (!isScopeIndexable(workspaceId, projectId, issueId, guard)) {
                    log.info("rag index skipped, scope not active or superseded eventId={} type=ISSUE sourceId={}", eventId, issueId);
                    ragIndexLogger.indexDone(eventId, issueId, 0, 0, 0);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                // Use the pre-fetched context (workspace-scope reindex) or fetch via the membership-
                // gated detail endpoint (HTTP / project-restore path, where the actor is a member).
                AiCoreClient.IssueRagContext issue = prefetched != null ? prefetched
                        : aiCoreClient.getIssueRagContext(issueId, actorUserId());
                if (issue == null) {
                    throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN, "Issue not accessible for RAG");
                }
                UUID docId = UUID.randomUUID();
                Document doc = documentBuilder.buildIssueDocument(workspaceId, projectId, issue, docId);
                ragIndexLogger.indexChunked(eventId, issueId, 1, "1-1", 0);
                long embStart = System.nanoTime();
                vectorStore.add(List.of(doc));
                RagRecordMaintenanceRepository.IndexFinalizeResult finalized = finalizeReplacement(
                        RagSourceType.ISSUE, issueId, List.of(docId), workspaceId, projectId, issueId, guard);
                if (!finalized.kept()) {
                    log.info("rag index reverted post-write, scope inactive or lifecycle version superseded "
                                    + "eventId={} type=ISSUE sourceId={}",
                            eventId, issueId);
                    ragIndexLogger.indexDone(eventId, issueId, 0, 0, (System.nanoTime() - start) / 1_000_000);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                int deleted = finalized.deletedOldCount();
                ragIndexLogger.embeddingDone(eventId, issueId, 1, modelProperties.getEmbeddingModel(),
                        (System.nanoTime() - embStart) / 1_000_000);
                ragIndexLogger.indexDone(eventId, issueId, 1, deleted, (System.nanoTime() - start) / 1_000_000);
                indexJobService.succeed(jobId, 1, deleted, (System.nanoTime() - start) / 1_000_000);
            } catch (Exception ex) {
                handleFailure(eventId, jobId, issueId, ex);
                throw ex;
            }
        });
    }

    /** Index a Comment (CRUD/MQ path, no lifecycle guard); delegates to the guarded overload. */
    public CompletableFuture<Void> indexComment(UUID eventId, UUID workspaceId, UUID projectId,
                                                UUID commentId, UUID issueId) {
        return indexComment(eventId, workspaceId, projectId, commentId, issueId, null);
    }

    /** Restore-driven Comment index - see {@link #indexIssue(UUID, UUID, UUID, UUID, LifecycleGuard)}. */
    public CompletableFuture<Void> indexComment(UUID eventId, UUID workspaceId, UUID projectId,
                                                UUID commentId, UUID issueId, LifecycleGuard guard) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.COMMENT, commentId,
                RagIndexJobService.JOB_INDEX, retryContext(commentContextMap(issueId, actorUserId(), guard)));
        return runIndexComment(jobId, eventId, workspaceId, projectId, commentId, issueId, null, guard);
    }

    /**
     * Index a Comment from a PRE-FETCHED {@link AiCoreClient.CommentRagContext} (no per-comment detail
     * fetch). Used by the workspace-scope reindex (blocking issue #3) - see {@link #indexIssueContext}.
     * Only the {@link LifecycleGuard} (NOT the content) is persisted (plan §3.6).
     */
    public CompletableFuture<Void> indexCommentContext(UUID eventId, UUID workspaceId, UUID projectId,
                                                        AiCoreClient.CommentRagContext comment, LifecycleGuard guard) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.COMMENT, comment.commentId(),
                RagIndexJobService.JOB_INDEX, retryContext(commentContextMap(comment.issueId(), actorUserId(), guard)));
        return runIndexComment(jobId, eventId, workspaceId, projectId, comment.commentId(), comment.issueId(), comment, guard);
    }

    /**
     * Retry entry point: re-runs the Comment index. For a workspace-restore job, re-fetch the content
     * via the bulk workspace context (plan §3.6); else membership. The guard is re-checked inside
     * {@link #runIndexComment} (blocking issue #2).
     */
    CompletableFuture<Void> retryIndexComment(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                              UUID commentId, UUID issueId, LifecycleGuard guard) {
        if (guard != null && RagLifecycleStateService.RESOURCE_WORKSPACE.equals(guard.type())) {
            AiCoreClient.CommentRagContext comment = findCommentInWorkspaceContext(workspaceId, commentId);
            if (comment == null) {
                indexJobService.succeed(jobId, 0, 0, 0);
                return CompletableFuture.completedFuture(null);
            }
            return runIndexComment(jobId, eventId, workspaceId, projectId, commentId, comment.issueId(), comment, guard);
        }
        return runIndexComment(jobId, eventId, workspaceId, projectId, commentId, issueId, null, guard);
    }

    /** Finds a comment's RAG context in the bulk workspace context (workspace-admin re-fetch on retry). */
    private AiCoreClient.CommentRagContext findCommentInWorkspaceContext(UUID workspaceId, UUID commentId) {
        AiCoreClient.WorkspaceReindexContext ctx = aiCoreClient.getWorkspaceReindexContext(workspaceId, actorUserId());
        if (ctx == null || ctx.projects() == null) {
            return null;
        }
        return ctx.projects().stream()
                .flatMap(p -> p.comments().stream())
                .filter(c -> commentId.equals(c.commentId()))
                .findFirst().orElse(null);
    }

    private CompletableFuture<Void> runIndexComment(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                                     UUID commentId, UUID issueId,
                                                     AiCoreClient.CommentRagContext prefetched,
                                                     LifecycleGuard guard) {
        return runAsync(() -> {
            long start = System.nanoTime();
            ragIndexLogger.indexStart(eventId, workspaceId, projectId, RagSourceType.COMMENT, commentId, null, 0);
            try {
                // Lifecycle guard (task card F #6, blocking issue #2): a comment under a
                // deleted/purged/superseded issue must not be (re)indexed.
                if (!isScopeIndexable(workspaceId, projectId, issueId, guard)) {
                    log.info("rag index skipped, scope not active or superseded eventId={} type=COMMENT sourceId={}", eventId, commentId);
                    ragIndexLogger.indexDone(eventId, commentId, 0, 0, 0);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                // Use the pre-fetched context (workspace-scope reindex) or fetch via the membership-
                // gated detail endpoint (HTTP / project-restore path, where the actor is a member).
                AiCoreClient.CommentRagContext comment = prefetched != null ? prefetched
                        : aiCoreClient.getCommentRagContext(commentId, issueId, actorUserId());
                if (comment == null) {
                    throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN, "Comment not accessible for RAG");
                }
                UUID docId = UUID.randomUUID();
                Document doc = documentBuilder.buildCommentDocument(workspaceId, projectId, comment, docId, issueId, 0L);
                ragIndexLogger.indexChunked(eventId, commentId, 1, "1-1", 0);
                long embStart = System.nanoTime();
                vectorStore.add(List.of(doc));
                RagRecordMaintenanceRepository.IndexFinalizeResult finalized = finalizeReplacement(
                        RagSourceType.COMMENT, commentId, List.of(docId), workspaceId, projectId, issueId, guard);
                if (!finalized.kept()) {
                    log.info("rag index reverted post-write, scope inactive or lifecycle version superseded "
                                    + "eventId={} type=COMMENT sourceId={}",
                            eventId, commentId);
                    ragIndexLogger.indexDone(eventId, commentId, 0, 0, (System.nanoTime() - start) / 1_000_000);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                int deleted = finalized.deletedOldCount();
                ragIndexLogger.embeddingDone(eventId, commentId, 1, modelProperties.getEmbeddingModel(),
                        (System.nanoTime() - embStart) / 1_000_000);
                ragIndexLogger.indexDone(eventId, commentId, 1, deleted, (System.nanoTime() - start) / 1_000_000);
                indexJobService.succeed(jobId, 1, deleted, (System.nanoTime() - start) / 1_000_000);
            } catch (Exception ex) {
                handleFailure(eventId, jobId, commentId, ex);
                throw ex;
            }
        });
    }

    /** Index a Project Document (CRUD/MQ path, no lifecycle guard); delegates to the guarded overload. */
    public CompletableFuture<Void> indexDocument(UUID eventId, UUID workspaceId, UUID projectId,
                                                 UUID documentId, String bucket, String objectKey,
                                                 String filename, String contentType) {
        return indexDocument(eventId, workspaceId, projectId, documentId, bucket, objectKey,
                filename, contentType, null);
    }

    /** Restore-driven Document index carrying the Project/Workspace lifecycle guard. */
    public CompletableFuture<Void> indexDocument(UUID eventId, UUID workspaceId, UUID projectId,
                                                 UUID documentId, String bucket, String objectKey,
                                                 String filename, String contentType, LifecycleGuard guard) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, RagSourceType.DOCUMENT, documentId,
                RagIndexJobService.JOB_INDEX,
                retryContext(docContextMap(bucket, objectKey, filename, contentType, guard)));
        return runIndexDocument(jobId, eventId, workspaceId, projectId, documentId, bucket, objectKey,
                filename, contentType, guard);
    }

    /** Retry entry point: re-runs the Document index against an existing job row (no new row). */
    CompletableFuture<Void> retryIndexDocument(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                               UUID documentId, String bucket, String objectKey,
                                               String filename, String contentType, LifecycleGuard guard) {
        return runIndexDocument(jobId, eventId, workspaceId, projectId, documentId, bucket, objectKey,
                filename, contentType, guard);
    }

    private CompletableFuture<Void> runIndexDocument(UUID jobId, UUID eventId, UUID workspaceId, UUID projectId,
                                                     UUID documentId, String bucket, String objectKey,
                                                     String filename, String contentType, LifecycleGuard guard) {
        return runAsync(() -> {
            long start = System.nanoTime();
            ragIndexLogger.indexStart(eventId, workspaceId, projectId, RagSourceType.DOCUMENT, documentId, filename, 0);
            try {
                // Documents rebuilt by Project/Workspace restore carry the same lifecycle guard as
                // Issues and Comments. Documents have no issueId; pass null for the issue axis.
                if (!isScopeIndexable(workspaceId, projectId, null, guard)) {
                    log.info("rag index skipped, scope inactive or lifecycle version superseded "
                                    + "eventId={} type=DOCUMENT sourceId={}", eventId, documentId);
                    ragIndexLogger.indexDone(eventId, documentId, 0, 0, 0);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                List<Document> chunks = extractAndChunk(bucket, objectKey, filename, contentType);
                List<Document> stamped = stampChunks(chunks, workspaceId, projectId, documentId, filename);
                ragIndexLogger.indexChunked(eventId, documentId, stamped.size(), textSplitter.chunkSizeRange(stamped),
                        ragProperties.getDocumentOverlap());

                long embStart = System.nanoTime();
                List<UUID> newIds = stamped.stream().map(d -> UUID.fromString(d.getId())).toList();
                embedInBatches(eventId, documentId, stamped);
                RagRecordMaintenanceRepository.IndexFinalizeResult finalized = finalizeReplacement(
                        RagSourceType.DOCUMENT, documentId, newIds, workspaceId, projectId, null, guard);
                if (!finalized.kept()) {
                    log.info("rag index reverted post-write, scope inactive or lifecycle version superseded "
                                    + "eventId={} type=DOCUMENT sourceId={}",
                            eventId, documentId);
                    ragIndexLogger.indexDone(eventId, documentId, 0, 0, (System.nanoTime() - start) / 1_000_000);
                    indexJobService.succeed(jobId, 0, 0, 0);
                    return;
                }
                // Only after every batch succeeds do we drop the source's old chunks (excluding
                // the new ones). On partial batch failure embedInBatches cleans up the new ids
                // and rethrows, so the old index survives and no half-baked chunks remain.
                int deleted = finalized.deletedOldCount();
                ragIndexLogger.embeddingDone(eventId, documentId, stamped.size(), modelProperties.getEmbeddingModel(),
                        (System.nanoTime() - embStart) / 1_000_000);
                ragIndexLogger.indexDone(eventId, documentId, stamped.size(), deleted, (System.nanoTime() - start) / 1_000_000);
                indexJobService.succeed(jobId, stamped.size(), deleted, (System.nanoTime() - start) / 1_000_000);
                ragEventPublisher.publishDocumentIndexed(documentId, projectId);
            } catch (Exception ex) {
                handleFailure(eventId, jobId, documentId, ex);
                ragEventPublisher.publishDocumentFailed(documentId, projectId, mapError(ex).name());
                throw ex;
            }
        });
    }

    /**
     * Delete every chunk for a source (Issue / Comment / Document). Driven by the
     * {@code rag.*.delete} MQ events so that after a business entity is deleted its old vectors
     * are no longer retrievable (M12-15). The DELETE is tracked as a job so a transient DB
     * failure does not silently leave deleted content in the vector store — the retry compensator
     * re-runs it. Completes exceptionally on failure so the consumer can roll back its claim.
     */
    public CompletableFuture<Void> deleteSource(UUID eventId, UUID workspaceId, UUID projectId,
                                                RagSourceType sourceType, UUID sourceId) {
        UUID jobId = indexJobService.start(eventId, workspaceId, projectId, sourceType, sourceId,
                RagIndexJobService.JOB_DELETE, null);
        return retryDeleteSource(jobId, eventId, sourceType, sourceId);
    }

    /** Retry entry point: re-runs the source delete against an existing job row (no new row). */
    CompletableFuture<Void> retryDeleteSource(UUID jobId, UUID eventId, RagSourceType sourceType, UUID sourceId) {
        return runAsync(() -> {
            long start = System.nanoTime();
            try {
                int deleted = maintenanceRepository.deleteBySource(sourceType.name(), sourceId.toString());
                ragIndexLogger.indexDone(eventId, sourceId, 0, deleted, (System.nanoTime() - start) / 1_000_000);
                indexJobService.succeed(jobId, 0, deleted, (System.nanoTime() - start) / 1_000_000);
                log.info("rag delete source eventId={} type={} sourceId={} deleted={}",
                        eventId, sourceType, sourceId, deleted);
            } catch (Exception ex) {
                handleFailure(eventId, jobId, sourceId, ex);
                throw ex;
            }
        });
    }

    private List<Document> extractAndChunk(String bucket, String objectKey, String filename, String contentType) {
        try (InputStream in = objectStorageService.getObject(bucket, objectKey)) {
            List<Document> raw = documentExtractor.extract(filename, contentType, in);
            List<Document> chunks = new ArrayList<>();
            for (Document d : raw) {
                chunks.addAll(textSplitter.split(d));
            }
            return chunks;
        } catch (java.io.IOException e) {
            throw new BizException(AiErrorCode.AI_RAG_EXTRACTION_FAILED, "Failed to close document stream");
        }
    }

    private List<Document> stampChunks(List<Document> chunks, UUID workspaceId, UUID projectId,
                                       UUID documentId, String filename) {
        String title = filename == null ? "Project Document" : filename;
        List<Document> stamped = new ArrayList<>(chunks.size());
        int idx = 0;
        for (Document chunk : chunks) {
            // Assign a fresh, deterministic-per-build id so the new chunks can be excluded from
            // the old-chunk delete and individually cleaned up on partial batch failure.
            java.util.UUID chunkId = java.util.UUID.randomUUID();
            stamped.add(documentBuilder.stampDocumentChunkWithId(chunk, workspaceId, projectId, documentId,
                    filename, title, idx++, chunkId));
        }
        return stamped;
    }

    /**
     * Embeds + persists the document chunks in batches fanned out onto the embedding executor.
     * Each batch is a single {@link VectorStore#add} call. If any batch fails, the chunks that
     * were already written in earlier batches are deleted so no half-baked partial index is left
     * searchable — the previous (still-good) index for the source is then preserved because the
     * old-chunk delete in {@code indexDocument} only runs after this method returns successfully.
     */
    private void embedInBatches(UUID eventId, UUID sourceId, List<Document> chunks) {
        int batchSize = Math.max(1, ragProperties.getEmbeddingBatchSize());
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        List<java.util.UUID> writtenIds = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < chunks.size(); i += batchSize) {
            List<Document> batch = chunks.subList(i, Math.min(i + batchSize, chunks.size()));
            List<Document> captured = new ArrayList<>(batch);
            CompletableFuture<Void> f = CompletableFuture.runAsync(() -> {
                vectorStore.add(captured);
                captured.forEach(d -> writtenIds.add(java.util.UUID.fromString(d.getId())));
                ragIndexLogger.embeddingDone(eventId, sourceId, captured.size(),
                        modelProperties.getEmbeddingModel(), 0);
            }, embeddingExecutor);
            futures.add(f);
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (CompletionException ce) {
            // Some batches may have succeeded and written partial chunks; remove them so the
            // store is not left with a half-indexed document while the old index is retained.
            try {
                if (!writtenIds.isEmpty()) {
                    maintenanceRepository.deleteByIds(new ArrayList<>(writtenIds));
                }
            } catch (Exception cleanupEx) {
                log.warn("rag partial-batch cleanup failed eventId={} sourceId={}: {}",
                        eventId, sourceId, cleanupEx.toString());
            }
            throw ce;
        }
    }

    /** Serializes a retry-context map to JSON for the {@code rag_index_jobs.context} column. */
    private String retryContext(Map<String, Object> ctx) {
        if (ctx == null || ctx.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(ctx);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize rag job retry context: {}", e.toString());
            return null;
        }
    }

    private static Map<String, Object> issueContextMap(UUID actorId) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        if (actorId != null) {
            ctx.put("actorId", actorId.toString());
        }
        return ctx;
    }

    /**
     * Retry context for a restore-driven Issue index (plan §10.3, blocking issues #2 + #3): persists
     * the {@link LifecycleGuard} (aggregate root + version) so a retry re-checks the version (skips if
     * a newer lifecycle event superseded - blocking issue #2) and, for a WORKSPACE restore, re-fetches
     * the content via the bulk workspace context (blocking issue #3). Stores ONLY ids/version
     * (plan §3.6 "RAG index job 只保留 ID、状态、计数和脱敏错误") - NOT the issue content.
     */
    private static Map<String, Object> issueContextMap(UUID actorId, LifecycleGuard guard) {
        Map<String, Object> ctx = issueContextMap(actorId);
        putGuard(ctx, guard);
        return ctx;
    }

    private static Map<String, Object> commentContextMap(UUID issueId, UUID actorId) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        if (issueId != null) {
            ctx.put("issueId", issueId.toString());
        }
        if (actorId != null) {
            ctx.put("actorId", actorId.toString());
        }
        return ctx;
    }

    /** Retry context for a restore-driven Comment index - see {@link #issueContextMap(UUID, LifecycleGuard)}. */
    private static Map<String, Object> commentContextMap(UUID issueId, UUID actorId, LifecycleGuard guard) {
        Map<String, Object> ctx = commentContextMap(issueId, actorId);
        putGuard(ctx, guard);
        return ctx;
    }

    /** Stores the lifecycle guard (type/resourceId/version) into the retry context map. */
    private static void putGuard(Map<String, Object> ctx, LifecycleGuard guard) {
        if (guard != null) {
            ctx.put("lifecycleType", guard.type());
            if (guard.resourceId() != null) {
                ctx.put("lifecycleResourceId", guard.resourceId().toString());
            }
            ctx.put("lifecycleVersion", guard.version());
        }
    }

    private static Map<String, Object> docContextMap(String bucket, String objectKey, String filename,
                                                     String contentType, LifecycleGuard guard) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("bucket", bucket);
        ctx.put("objectKey", objectKey);
        if (filename != null) {
            ctx.put("filename", filename);
        }
        if (contentType != null) {
            ctx.put("contentType", contentType);
        }
        putGuard(ctx, guard);
        return ctx;
    }

    private RagRecordMaintenanceRepository.IndexFinalizeResult finalizeReplacement(
            RagSourceType sourceType, UUID sourceId, List<UUID> newIds,
            UUID workspaceId, UUID projectId, UUID issueId, LifecycleGuard guard) {
        return maintenanceRepository.finalizeSourceReplacement(
                sourceType.name(), sourceId.toString(), newIds, workspaceId, projectId, issueId,
                guard == null ? null : guard.type(),
                guard == null ? null : guard.resourceId(),
                guard == null ? null : guard.version());
    }

    private void handleFailure(UUID eventId, UUID jobId, UUID sourceId, Exception ex) {
        AiErrorCode code = mapError(ex);
        log.warn("RAG index failed eventId={} sourceId={}: {}", eventId, sourceId, ex.toString());
        ragIndexLogger.indexError(eventId, sourceId, code.name(), ex.getMessage(), true);
        indexJobService.fail(jobId, code.name(), ex.getMessage());
    }

    private static AiErrorCode mapError(Exception ex) {
        if (ex instanceof BizException biz && biz.getErrorCode() instanceof AiErrorCode ai) {
            return ai;
        }
        return AiErrorCode.AI_RAG_EMBEDDING_FAILED;
    }

    private UUID actorUserId() {
        // RAG indexing is driven by MQ events; the actor is resolved from the MDC userId header
        // (set by the common-mq advice chain from the original publisher). core-service fail-closes
        // when absent, which is the correct behaviour for an indexing task.
        String uid = MDC.get("userId");
        if (uid != null && !uid.isBlank()) {
            try {
                return UUID.fromString(uid);
            } catch (IllegalArgumentException ignored) {
                // fall through
            }
        }
        return null;
    }

    /**
     * Lifecycle index guard (task card F #6, blocking issue #2). Returns true when:
     * <ul>
     *   <li>the source's scope is ACTIVE (no DELETED/PURGED ancestor) - a stale async index job
     *       completing after a delete must not revive deleted vectors; AND</li>
     *   <li>for a restore-driven index ({@code guard} non-null), the aggregate root's CURRENT
     *       lifecycle version still equals {@code guard.version()} - a stale RESTORED v2 reindex
     *       retrying after RESTORED v4 must NOT write (it would overwrite v4's vectors with v2's
     *       content and delete v4's newer chunks, plan §10.3).</li>
     * </ul>
     * {@code guard} is null for non-lifecycle indexes (HTTP manual reindex, {@code rag.*.index} MQ
     * events) - those skip the version check.
     */
    private boolean isScopeIndexable(UUID workspaceId, UUID projectId, UUID issueId, LifecycleGuard guard) {
        if (!lifecycleStateService.isScopeActive(workspaceId, projectId, issueId)) {
            return false;
        }
        if (guard != null && guard.version() > 0) {
            return lifecycleStateService.isCurrentVersion(guard.type(), guard.resourceId(), guard.version());
        }
        return true;
    }

    private CompletableFuture<Void> runAsync(Runnable runnable) {
        // Submit on the RAG executor; MdcTaskDecorator copies traceId/eventId/userId into the
        // worker thread. We resolve on the same future so the caller can join if it wants to.
        return CompletableFuture.runAsync(runnable, ragExecutor);
    }
}
