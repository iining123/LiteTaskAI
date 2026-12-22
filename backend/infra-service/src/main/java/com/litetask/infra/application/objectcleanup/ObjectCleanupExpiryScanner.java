package com.litetask.infra.application.objectcleanup;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Scheduled scanner (plan §9.5, blocking issue #1) that creates {@code object_cleanup_tasks} for
 * independently soft-deleted file assets whose 30-day purge window has elapsed.
 *
 * <p>The cleanup queue is drained by {@link ObjectCleanupJob}, but a task only exists if someone
 * enqueued it. Parent-purge events (workspace/project/issue purged) enqueue via
 * {@link ObjectCleanupEnqueueService}; a file or document deleted <em>on its own</em> is not under a
 * purged parent, so without this scanner its S3 object and metadata would never be cleaned up. This
 * scanner closes that gap: every {@link ObjectCleanupProperties#getExpiryScanMs()} it selects
 * soft-deleted assets with {@code purge_after <= now} that have no cleanup task yet and inserts one
 * (deduped by the {@code (bucket, object_key)} unique index). {@link ObjectCleanupService} then
 * deletes the object and hard-purges the metadata.
 *
 * <p>Why a scanner and not enqueue-at-delete: {@code object_cleanup_tasks} has no {@code purge_after}
 * column - a PENDING task is claimed immediately. Enqueueing at delete time would therefore delete
 * the S3 object at the next job run, destroying the 30-day restore window. The scanner enqueues only
 * once {@code purge_after} has elapsed, so the object survives the restore window exactly as long as a
 * parent-purged asset's would (plan §2.4: restore is refused once {@code purge_after <= now}, so there
 * is no restore-after-enqueue race - an expired asset can no longer be revived).
 *
 * <p>Like {@link ObjectCleanupJob} this bean is loaded only when
 * {@code litetask.retention.object-cleanup.enabled=true} (it relies on the {@code @EnableScheduling}
 * on that job to activate its {@code @Scheduled}). The scanner only inserts tasks - it never calls S3
 * - so a short interval is cheap and safe to run on the scheduler thread.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "litetask.retention.object-cleanup", name = "enabled", havingValue = "true")
public class ObjectCleanupExpiryScanner {

    private final FileAssetMapper fileAssetMapper;
    private final ObjectCleanupMapper objectCleanupMapper;
    private final ObjectCleanupProperties properties;
    private final RetentionClock retentionClock;

    /**
     * Scans expired soft-deleted assets in pages and enqueues a cleanup task for each. Stops as soon
     * as a page is short (no more expired assets) or {@link ObjectCleanupProperties#getMaxBatchesPerRun()}
     * pages have been processed in this run. Never throws: an unexpected error is logged so the
     * scheduler thread survives for the next run. As each page's tasks are inserted, the next page's
     * {@code NOT EXISTS} filter naturally skips them, so pagination is self-stabilizing.
     */
    @Scheduled(fixedDelayString = "${litetask.retention.object-cleanup.expiry-scan-ms:300000}")
    public void scanExpiredAssets() {
        String jobTraceId = UUID.randomUUID().toString();
        MDC.put("traceId", jobTraceId);
        MDC.put("jobTraceId", jobTraceId);
        try {
            Instant now = retentionClock.now();
            int pageSize = Math.max(1, properties.getBatchSize());
            int totalEnqueued = 0;
            for (int page = 1; page <= properties.getMaxBatchesPerRun(); page++) {
                List<FileAssetEntity> expired = fileAssetMapper.selectExpiredForEnqueue(now, pageSize);
                if (expired.isEmpty()) {
                    break;
                }
                for (FileAssetEntity asset : expired) {
                    // ON CONFLICT (bucket, object_key) DO NOTHING: a race between this scan and a
                    // parent-purge enqueue (or a concurrent instance) is a no-op, not a duplicate.
                    if (objectCleanupMapper.insertIgnoreOnConflict(
                            UUID.randomUUID(), asset.getId(), asset.getBucket(), asset.getObjectKey(),
                            "asset_expired", now) > 0) {
                        totalEnqueued++;
                    }
                }
                if (expired.size() < pageSize) {
                    break; // last page - no more expired assets to enqueue this run
                }
            }
            if (totalEnqueued > 0) {
                log.info("event=object_cleanup_expiry_enqueue jobTraceId={} totalEnqueued={}",
                        jobTraceId, totalEnqueued);
            }
        } catch (Exception e) {
            log.error("event=object_cleanup_expiry_enqueue_failed jobTraceId={} error={}",
                    jobTraceId, e.toString(), e);
        } finally {
            MDC.clear();
        }
    }
}
