package com.litetask.infra.application.objectcleanup;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Scheduled driver for {@link ObjectCleanupService} (task card E). Runs on a fixed delay (default
 * 30s, plan §11.1) and drains up to {@link ObjectCleanupProperties#getMaxBatchesPerRun()} batches per
 * invocation, stopping as soon as a batch claims nothing.
 *
 * <p>{@link EnableScheduling} is on this bean (and only loaded when {@code enabled=true}, so it is
 * inert in contexts that do not opt in - the OpenAPI / smoke / DB-mapper test contexts never start a
 * scheduler thread pool). infra-service has no other {@code @Scheduled} methods.
 *
 * <p>The entry point generates a {@code jobTraceId}, puts it in the MDC (under both {@code traceId}
 * and {@code jobTraceId}) and clears the MDC in {@code finally} so nothing leaks to the scheduler
 * thread's next task. It never throws: a processing error is caught at the batch boundary inside
 * {@link ObjectCleanupService#processBatch} (per-task try/catch), and any other unexpected error is
 * caught here so the scheduler thread survives. Mirrors core-service {@code RetentionPurgeJob}.
 */
@Slf4j
@Component
@EnableScheduling
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "litetask.retention.object-cleanup", name = "enabled", havingValue = "true")
public class ObjectCleanupJob {

    private final ObjectCleanupService objectCleanupService;
    private final ObjectCleanupProperties properties;

    /**
     * Scheduled entry point (fixed delay, default 30s) for draining the cleanup queue. Returns
     * immediately when the subsystem is disabled. Otherwise drains up to
     * {@link ObjectCleanupProperties#getMaxBatchesPerRun()} batches, stopping early as soon as a
     * batch claims nothing (queue empty). Puts a fresh {@code jobTraceId} in the MDC for the run's
     * logs and never throws: an unexpected error (e.g. claim transaction) is caught at the batch
     * boundary so the scheduler thread survives and the next scheduled fire retries with a fresh
     * trace.
     */
    @Scheduled(fixedDelayString = "${litetask.retention.object-cleanup.delay-ms:30000}")
    public void runCleanup() {
        if (!properties.isEnabled()) {
            return;
        }

        String jobTraceId = UUID.randomUUID().toString();
        MDC.put("traceId", jobTraceId);
        MDC.put("jobTraceId", jobTraceId);
        try {
            int totalProcessed = 0;
            for (int batch = 1; batch <= properties.getMaxBatchesPerRun(); batch++) {
                int processed;
                try {
                    processed = objectCleanupService.processBatch();
                } catch (Exception e) {
                    // Per-task errors are already handled inside processBatch. Reaching here is an
                    // unexpected failure (e.g. claim transaction) - stop the run and let the next
                    // scheduled fire retry with a fresh trace.
                    log.error("event=object_cleanup_failed jobTraceId={} batch={} processedSoFar={} error={}",
                            jobTraceId, batch, totalProcessed, e.toString(), e);
                    return;
                }
                if (processed == 0) {
                    break;
                }
                totalProcessed += processed;
                log.info("event=object_cleanup_progress jobTraceId={} batch={} processed={} totalProcessed={}",
                        jobTraceId, batch, processed, totalProcessed);
            }
            if (totalProcessed > 0) {
                log.info("event=object_cleanup_completed jobTraceId={} totalProcessed={}",
                        jobTraceId, totalProcessed);
            }
        } catch (Exception e) {
            log.error("event=object_cleanup_failed jobTraceId={} error={}", jobTraceId, e.toString(), e);
        } finally {
            MDC.clear();
        }
    }
}
