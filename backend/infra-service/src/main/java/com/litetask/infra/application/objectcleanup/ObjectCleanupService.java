package com.litetask.infra.application.objectcleanup;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.infra.domain.file.ObjectCleanupTaskEntity;
import com.litetask.infra.domain.file.ObjectCleanupTaskStatus;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Orchestrates one batch of the object-cleanup queue (task card E). NOT transactional itself: the S3
 * {@code deleteObject} call MUST run outside any DB transaction (task card E #3) so a slow / hung
 * object store cannot hold business-row locks. The two transactional boundaries - claiming tasks
 * (FOR UPDATE SKIP LOCKED + lease) and finalizing success (hard-purge metadata + COMPLETED) - live
 * in {@link ObjectCleanupTransactionService} and are called through Spring's proxy.
 *
 * <p>Per-task flow ({@link #processOne}):
 * <ol>
 *   <li>Active-binding guard (#4): if any {@code file_binding} with {@code deleted_at IS NULL} still
 *       references an asset on this (bucket, object_key), forbid deletion -> {@code CONFLICT} + alert.</li>
 *   <li>S3 {@code deleteObject} (outside tx); a missing object is success (#3).</li>
 *   <li>On success: {@link ObjectCleanupTransactionService#finalizeCompleted} hard-purges the
 *       binding/document/asset metadata and marks the task {@code COMPLETED} (#5).</li>
 *   <li>On failure: {@code markFailed} with exponential backoff, or {@code DEAD} once retries are
 *       exhausted (#2). Error text is redacted (#7).</li>
 * </ol>
 *
 * <p>Logs never record object-storage credentials: only taskId / bucket / objectKey / retryCount /
 * status / a redacted error summary. {@link #redact} strips credential patterns as defense-in-depth.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "litetask.retention.object-cleanup", name = "enabled", havingValue = "true")
public class ObjectCleanupService {

    private final ObjectCleanupMapper objectCleanupMapper;
    private final ObjectCleanupTransactionService transactionService;
    private final ObjectStorageService objectStorageService;
    private final RetentionClock retentionClock;
    private final ObjectCleanupProperties properties;

    /**
     * Enqueues a cleanup task for one object. Deduplicated by the {@code (bucket, object_key)} unique
     * index via {@code ON CONFLICT DO NOTHING} (#6): a repeat enqueue for the same object is a no-op.
     *
     * @return true if a new task was inserted, false if one already existed (deduped).
     */
    public boolean enqueue(UUID fileId, String bucket, String objectKey, String reason) {
        Instant now = retentionClock.now();
        int inserted = objectCleanupMapper.insertIgnoreOnConflict(
                UUID.randomUUID(), fileId, bucket, objectKey, reason, now);
        if (inserted == 0) {
            log.debug("event=object_cleanup_enqueue_dedup bucket={} objectKey={} reason={}", bucket, objectKey, reason);
        } else {
            log.info("event=object_cleanup_enqueued bucket={} objectKey={} reason={} fileId={}",
                    bucket, objectKey, reason, fileId);
        }
        return inserted > 0;
    }

    /**
     * Claims and processes up to {@link ObjectCleanupProperties#getBatchSize()} due tasks. Returns the
     * number of tasks attempted (0 = nothing due; the caller stops the run). A task that fails or
     * conflicts still counts as processed - it has been transitioned out of PROCESSING, so the next
     * claim will not pick it up immediately.
     */
    public int processBatch() {
        Instant now = retentionClock.now();
        List<ObjectCleanupTaskEntity> claimed = transactionService.claimTasks(
                now, properties.getBatchSize(), properties.getLeaseDuration());
        if (claimed.isEmpty()) {
            return 0;
        }
        int processed = 0;
        for (ObjectCleanupTaskEntity task : claimed) {
            try {
                processOne(task, now);
            } catch (Exception e) {
                // processOne handles expected outcomes (S3 error -> markFailed; conflict -> markConflict).
                // Reaching here means an unexpected error (e.g. DB) - the task stays PROCESSING and its
                // lease will expire, so a later run re-claims it and re-runs the idempotent flow.
                log.error("event=object_cleanup_failed taskId={} bucket={} objectKey={} error={}",
                        task.getId(), task.getBucket(), task.getObjectKey(), redact(e), e);
            }
            processed++;
        }
        return processed;
    }

    void processOne(ObjectCleanupTaskEntity task, Instant now) {
        UUID taskId = task.getId();
        String bucket = task.getBucket();
        String objectKey = task.getObjectKey();

        // 1. Active-binding guard (#4): forbid deletion while the object is still referenced.
        int activeBindings = objectCleanupMapper.countActiveBindingsByObject(bucket, objectKey);
        if (activeBindings > 0) {
            log.warn("event=object_cleanup_conflict taskId={} bucket={} objectKey={} activeBindings={} "
                            + "reason=active_file_binding_exists - object still referenced, deletion forbidden",
                    taskId, bucket, objectKey, activeBindings);
            objectCleanupMapper.markConflict(taskId,
                    "active file_binding exists (" + activeBindings + ")", now);
            return;
        }

        // 2. S3 delete - OUTSIDE any DB transaction (#3). Missing object is success (idempotent).
        try {
            objectStorageService.deleteObject(bucket, objectKey);
        } catch (Exception e) {
            markFailedOrDead(task, now, e);
            return;
        }

        // 3. Success: new transaction to hard-purge metadata + COMPLETED (#5).
        transactionService.finalizeCompleted(taskId, bucket, objectKey, now);
        log.info("event=object_cleanup_completed taskId={} bucket={} objectKey={}", taskId, bucket, objectKey);
    }

    /**
     * Records a failed delete attempt: retry_count + 1, exponential backoff for the next retry, or
     * DEAD once retries are exhausted (#2). DEAD when the failure count exceeds
     * {@link ObjectCleanupProperties#getMaxRetries()} (the initial attempt plus that many retries).
     */
    private void markFailedOrDead(ObjectCleanupTaskEntity task, Instant now, Throwable error) {
        String redacted = redact(error);
        int priorFailures = task.getRetryCount();
        int newRetryCount = priorFailures + 1;
        boolean dead = newRetryCount > properties.getMaxRetries();
        String newStatus = dead
                ? ObjectCleanupTaskStatus.DEAD.name()
                : ObjectCleanupTaskStatus.FAILED.name();
        Instant nextRetryAt = dead ? null : computeBackoff(priorFailures);

        log.warn("event=object_cleanup_failed taskId={} bucket={} objectKey={} priorFailures={} "
                        + "newRetryCount={} newStatus={} nextRetryAt={} error={}",
                task.getId(), task.getBucket(), task.getObjectKey(),
                priorFailures, newRetryCount, newStatus, nextRetryAt, redacted);
        objectCleanupMapper.markFailed(task.getId(), newStatus, nextRetryAt, redacted, now);

        if (dead) {
            log.error("event=object_cleanup_dead taskId={} bucket={} objectKey={} retryCount={} "
                            + "reason=max_retries_exhausted - manual intervention required",
                    task.getId(), task.getBucket(), task.getObjectKey(), newRetryCount);
        }
    }

    /**
     * Exponential backoff for the next retry: {@code now + min(base * 2^priorFailures, cap)}.
     * {@code priorFailures} is the count BEFORE this failure (0 on the first failure -> base delay),
     * so the wait grows with each successive failure.
     */
    Instant computeBackoff(int priorFailures) {
        long exponent = Math.min(priorFailures, 30);
        long delay = Math.min(properties.getBackoffBaseMs() * (1L << exponent), properties.getBackoffMaxMs());
        return retentionClock.now().plusMillis(delay);
    }

    /**
     * Builds a credential-free error summary for {@code last_error} (VARCHAR(1000)) and logs. Strips
     * common credential patterns and URL-embedded creds as defense-in-depth - {@code S3ObjectStorageService}
     * messages are "S3 deleteObject failed for bucket=X key=Y" with no creds, but a wrapped cause
     * could carry an endpoint URL or Authorization header.
     */
    static String redact(Throwable e) {
        String msg = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
        msg = msg.replaceAll("(?i)(access[-_]?key|secret[-_]?key|password|authorization|secret|token)[=:]\\s*[^\\s,;\\]]+", "$1=***");
        msg = msg.replaceAll("(?i)(https?://)[^@\\s/]+:[^@\\s/]+(@)", "$1***$2");
        if (msg.length() > 900) {
            msg = msg.substring(0, 900) + "...";
        }
        return msg;
    }
}
