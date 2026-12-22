package com.litetask.ai.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.rag.domain.RagIndexJobEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

/**
 * Backstop compensator for RAG indexing failures.
 *
 * <p>The {@link RagIndexConsumer} now fails synchronously (rolls back its idempotent claim and
 * rethrows so RabbitMQ retries / DLQs). But two gaps remain that this job closes:
 * <ul>
 *   <li>the consumer itself crashed mid-index (job stuck in STARTED);</li>
 *   <li>RabbitMQ retries were exhausted / the message went to the DLQ, but the source still needs
 *       indexing.</li>
 * </ul>
 * It scans {@code rag_index_jobs} for FAILED jobs under their retry budget (and STARTED jobs stuck
 * longer than a threshold), re-runs the matching {@link RagIndexService} method from the persisted
 * context, and marks the job DEAD once the budget is exhausted. Index/delete methods are
 * idempotent (re-index writes new chunks then deletes old-by-source; delete-by-source is a no-op
 * when nothing matches), so retries are safe.
 */
@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
public class RagIndexRetryJob {

    private static final int MAX_RETRY = 5;
    private static final int BATCH = 50;
    /** A STARTED job older than this is assumed to be from a crashed consumer and retried. */
    private static final long STUCK_MINUTES = 10;

    private final RagIndexJobService indexJobService;
    private final RagIndexService ragIndexService;
    private final ObjectMapper objectMapper;

    /**
     * Scheduled compensation pass (default every 60s, {@code litetask.ai.rag.retry.delay-ms}):
     * re-runs FAILED jobs still under the retry budget and STARTED jobs stuck longer than
     * {@value #STUCK_MINUTES} minutes (a crashed consumer), then marks a job DEAD once its retries
     * are exhausted. Index/delete methods are idempotent, so re-running them is safe.
     */
    @Scheduled(fixedDelayString = "${litetask.ai.rag.retry.delay-ms:60000}")
    public void retryFailedJobs() {
        List<RagIndexJobEntity> failed = indexJobService.listRetryable(MAX_RETRY, BATCH);
        for (RagIndexJobEntity job : failed) {
            retry(job);
        }
        List<RagIndexJobEntity> stuck = indexJobService.listStuck(LocalDateTime.now().minusMinutes(STUCK_MINUTES), BATCH);
        for (RagIndexJobEntity job : stuck) {
            log.warn("rag job stuck STARTED > {}min, retrying jobId={} sourceType={} sourceId={}",
                    STUCK_MINUTES, job.getId(), job.getSourceType(), job.getSourceId());
            retry(job);
        }
    }

    private void retry(RagIndexJobEntity job) {
        // markRetrying returns the FRESH post-increment retry count; using the stale in-memory
        // job snapshot (fetched before the increment) was the 4→5 DEAD-boundary bug — the row's
        // retry_count hit 5 but the check still saw 4, so the job stuck at FAILED/5 forever.
        int retryCount = indexJobService.markRetrying(job.getId());
        // The compensator runs on a scheduled thread with empty MDC. Issue/Comment indexing
        // callback into core-service via AiCoreClient, which NPEs on userId.toString() when the
        // actor is null. Restore the actor persisted in the job context so the retry authenticates
        // as the original user (matches the original MQ-driven indexing path).
        UUID actorId = contextActorId(job);
        try (org.slf4j.MDC.MDCCloseable ignored = mdcUserId(actorId)) {
            try {
                doRetry(job).join();
                // success path flips the job to INDEXED inside RagIndexService; nothing else to do.
            } catch (Exception ex) {
                Throwable cause = ex instanceof CompletionException ce && ce.getCause() != null
                        ? ce.getCause() : ex;
                log.warn("rag retry attempt failed jobId={} retryCount={}: {}",
                        job.getId(), retryCount, cause.toString());
                // An asynchronous RagIndexService failure normally marks the row FAILED itself.
                // Workspace-scoped Issue/Comment retries are different: their Core context fetch is
                // synchronous and may throw before a CompletableFuture is returned, leaving the row
                // at the STARTED value written by markRetrying(). Explicitly fail every under-budget
                // attempt so it is eligible for the next 60-second FAILED scan instead of waiting for
                // the 10-minute stuck-STARTED backstop. The update is idempotent for async failures.
                if (retryCount >= MAX_RETRY) {
                    indexJobService.markDead(job.getId(), "retries exhausted: " + cause);
                } else {
                    indexJobService.fail(job.getId(), AiErrorCode.AI_RAG_EMBEDDING_FAILED.name(),
                            cause.getMessage());
                }
            }
        }
    }

    private static org.slf4j.MDC.MDCCloseable mdcUserId(UUID actorId) {
        if (actorId == null) {
            return null;
        }
        return org.slf4j.MDC.putCloseable("userId", actorId.toString());
    }

    private java.util.concurrent.CompletableFuture<Void> doRetry(RagIndexJobEntity job) {
        RagSourceType type = RagSourceType.valueOf(job.getSourceType());
        UUID eventId = job.getEventId() != null ? job.getEventId() : UUID.randomUUID();
        boolean isDelete = RagIndexJobService.JOB_DELETE.equals(job.getJobType());
        if (isDelete) {
            return ragIndexService.retryDeleteSource(job.getId(), eventId, type, job.getSourceId());
        }
        // The guard (restore-driven jobs) is read from the context and re-checked inside the retry
        // (blocking issue #2: a stale version skips). For a WORKSPACE guard, the retry re-fetches the
        // content via the bulk workspace context (blocking issue #3: the job stores only ids, plan §3.6).
        LifecycleGuard guard = contextGuard(job);
        return switch (type) {
            case ISSUE -> ragIndexService.retryIndexIssue(job.getId(), eventId, job.getWorkspaceId(),
                    job.getProjectId(), job.getSourceId(), guard);
            case COMMENT -> ragIndexService.retryIndexComment(job.getId(), eventId, job.getWorkspaceId(),
                    job.getProjectId(), job.getSourceId(), contextIssueId(job), guard);
            case DOCUMENT -> ragIndexService.retryIndexDocument(job.getId(), eventId, job.getWorkspaceId(),
                    job.getProjectId(), job.getSourceId(), contextText(job, "bucket"), contextText(job, "objectKey"),
                    contextText(job, "filename"), contextText(job, "contentType"), guard);
        };
    }

    /**
     * Reads the {@link LifecycleGuard} (restore-driven jobs) from the job context, or null for
     * non-lifecycle jobs (HTTP/MQ) - those skip the version check. The guard stores ONLY the
     * aggregate type/resourceId/version (plan §3.6) - NOT the issue/comment content.
     */
    private LifecycleGuard contextGuard(RagIndexJobEntity job) {
        JsonNode n = parseContext(job);
        if (n == null) {
            return null;
        }
        JsonNode typeNode = n.get("lifecycleType");
        if (typeNode == null || typeNode.isNull()) {
            return null;
        }
        JsonNode idNode = n.get("lifecycleResourceId");
        JsonNode versionNode = n.get("lifecycleVersion");
        if (idNode == null || idNode.isNull() || versionNode == null || !versionNode.canConvertToLong()) {
            return null;
        }
        try {
            return new LifecycleGuard(typeNode.asText(), UUID.fromString(idNode.asText()), versionNode.asLong());
        } catch (IllegalArgumentException e) {
            log.warn("rag job lifecycle guard unparseable jobId={}: {}", job.getId(), e.toString());
            return null;
        }
    }

    private UUID contextIssueId(RagIndexJobEntity job) {
        return contextUuid(job, "issueId");
    }

    private UUID contextActorId(RagIndexJobEntity job) {
        return contextUuid(job, "actorId");
    }

    private UUID contextUuid(RagIndexJobEntity job, String field) {
        JsonNode n = parseContext(job);
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        try {
            return UUID.fromString(v.asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String contextText(RagIndexJobEntity job, String field) {
        JsonNode n = parseContext(job);
        if (n == null) {
            return null;
        }
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private JsonNode parseContext(RagIndexJobEntity job) {
        if (job.getContext() == null || job.getContext().isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(job.getContext());
        } catch (Exception e) {
            log.warn("rag job context unparseable jobId={}: {}", job.getId(), e.toString());
            return null;
        }
    }
}
