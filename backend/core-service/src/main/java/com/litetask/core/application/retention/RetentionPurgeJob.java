package com.litetask.core.application.retention;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.core.dto.response.PurgeBacklogResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;

/**
 * Scheduled physical-purge of aggregates past their 30-day {@code purge_after} deadline.
 *
 * <p>Each run purges six levels in order - Workspace -> Project -> Issue -> Comment -> State ->
 * Label (plan §8.2). Each level only claims independently-expired resources whose parents are STILL
 * ACTIVE, so a resource under a soft-deleted parent is left for that parent's aggregate purge (no
 * double-processing). Workspace/Project claim ONE root per transaction (large subtrees); Issue/
 * Comment/State/Label claim a small {@code batchSize} batch per transaction.
 *
 * <p>Each level loops up to {@link RetentionPurgeProperties#getMaxBatchesPerRun()} batches, stopping
 * as soon as a batch claims nothing. If ANY batch fails, its transaction has already rolled back (no
 * half aggregate); the run stops there (yielding to the next scheduled run, which re-claims the same
 * rows with a fresh trace - plan §8.5). Already-committed batches/levels are unaffected.
 *
 * <p>The scheduled entry point generates a {@code jobTraceId}, puts it in the MDC (under both
 * {@code traceId} and {@code jobTraceId}), and clears the MDC in {@code finally} so nothing leaks to
 * the scheduler thread's next task. The entry point never throws. {@link org.springframework.scheduling
 * .annotation.EnableScheduling} is already on {@code OutboxPublisherJob}, so this {@code @Scheduled}
 * method is picked up without re-enabling it.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RetentionPurgeJob {

    private final RetentionPurgeBatchService purgeBatchService;
    private final RetentionClock retentionClock;
    private final RetentionPurgeProperties properties;
    private final RetentionPurgeBacklogService backlogService;

    /**
     * Scheduled entry point (default daily 03:17 UTC, tunable via
     * {@code litetask.retention.purge.cron}/{@code .zone}). Returns immediately when
     * {@link RetentionPurgeProperties#isEnabled()} is false; when
     * {@link RetentionPurgeProperties#isDryRun()} is true it only logs the expired-row backlog and
     * returns. Otherwise runs the six purge levels (Workspace -> Project -> Issue -> Comment -> State ->
     * Label). Generates a {@code jobTraceId}, puts it in the MDC under {@code traceId}/{@code jobTraceId},
     * and clears the MDC in a {@code finally} block. Never throws.
     */
    @Scheduled(cron = "${litetask.retention.purge.cron:0 17 3 * * *}",
            zone = "${litetask.retention.purge.zone:UTC}")
    public void runPurge() {
        if (!properties.isEnabled()) {
            return;
        }

        String jobTraceId = UUID.randomUUID().toString();
        MDC.put("traceId", jobTraceId);
        MDC.put("jobTraceId", jobTraceId);
        try {
            if (properties.isDryRun()) {
                // Dry-run (plan §16.1 step 8): log the expired-row backlog per type, delete nothing.
                // Lets an operator shadow-check before flipping dry-run=false to enable real purge.
                logBacklog(jobTraceId);
                return;
            }
            purgeWithTrace(jobTraceId);
        } catch (Exception e) {
            // A batch failure is already handled inside purgeWithTrace (logged + run stopped). Any
            // OTHER unexpected error (e.g. clock) is caught here so the scheduler thread survives.
            log.error("event=retention_purge_failed jobTraceId={} error={}",
                    jobTraceId, e.toString(), e);
        } finally {
            MDC.clear();
        }
    }

    private void logBacklog(String jobTraceId) {
        PurgeBacklogResponse backlog = backlogService.backlog();
        log.info("event=retention_purge_dry_run jobTraceId={} now={} workspaces={} projects={} "
                        + "issues={} comments={} states={} labels={} (dry-run: nothing purged)",
                jobTraceId, backlog.now(), backlog.workspaces(), backlog.projects(),
                backlog.issues(), backlog.comments(), backlog.states(), backlog.labels());
    }

    private void purgeWithTrace(String jobTraceId) {
        // One cutoff per run so the whole run uses a stable deadline (a resource that expires mid-run
        // is picked up on the next run - the product guarantees "at least 30 days", not "on the second").
        Instant now = retentionClock.now();
        log.info("event=retention_purge_started jobTraceId={} now={}", jobTraceId, now);

        int totalPurged = 0;
        // Order matters: Workspace first (cleans expired workspaces + all descendants), then Project
        // (expired projects with active workspace), then the leaf aggregates. A -1 return means a
        // batch failed and the run must stop (the failure was already logged at the batch boundary);
        // later levels do NOT run after a failure.
        List<Map.Entry<String, IntFunction<Integer>>> levels = List.of(
                Map.entry("workspace", bs -> purgeBatchService.purgeWorkspaceBatch(now)),
                Map.entry("project", bs -> purgeBatchService.purgeProjectBatch(now)),
                Map.entry("issue", bs -> purgeBatchService.purgeIssueBatch(now, bs)),
                Map.entry("comment", bs -> purgeBatchService.purgeCommentBatch(now, bs)),
                Map.entry("state", bs -> purgeBatchService.purgeStateBatch(now, bs)),
                Map.entry("label", bs -> purgeBatchService.purgeLabelBatch(now, bs))
        );
        for (Map.Entry<String, IntFunction<Integer>> level : levels) {
            int purged = runLevel(level.getKey(), jobTraceId, totalPurged, level.getValue());
            if (purged < 0) {
                log.info("event=retention_purge_completed jobTraceId={} totalPurged={} "
                                + "(stopped early after a failed batch)", jobTraceId, totalPurged);
                return;
            }
            totalPurged += purged;
        }

        log.info("event=retention_purge_completed jobTraceId={} totalPurged={}", jobTraceId, totalPurged);
    }

    /**
     * Runs one purge level: loops up to {@code maxBatchesPerRun} batches, each a transaction. Returns
     * the number of aggregates purged at this level (0 = nothing eligible), or {@code -1} if a batch
     * failed (the failure is logged here; the caller stops the whole run). Never throws.
     *
     * @param batchFn applies one batch given the configured batch size. Workspace/Project ignore the
     *               size (they claim one root per transaction); Issue/Comment/State/Label use it.
     */
    private int runLevel(String level, String jobTraceId, int purgedSoFar, IntFunction<Integer> batchFn) {
        int levelTotal = 0;
        for (int batch = 1; batch <= properties.getMaxBatchesPerRun(); batch++) {
            int purged;
            try {
                Integer result = batchFn.apply(properties.getBatchSize());
                purged = result == null ? 0 : result;
            } catch (Exception e) {
                // The batch transaction has already rolled back (no half aggregate committed). Stop
                // the run: the next scheduled run re-claims these rows with a fresh trace.
                log.error("event=retention_purge_failed jobTraceId={} level={} batch={} batchSize={} "
                                + "purgedSoFar={} error={}",
                        jobTraceId, level, batch, properties.getBatchSize(),
                        purgedSoFar + levelTotal, e.toString(), e);
                return -1;
            }
            if (purged == 0) {
                break;
            }
            levelTotal += purged;
            log.info("event=retention_purge_progress jobTraceId={} level={} batch={} purged={} levelTotal={}",
                    jobTraceId, level, batch, purged, levelTotal);
        }
        return levelTotal;
    }
}
