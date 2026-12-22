package com.litetask.core.application.retention;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tuning for the {@link RetentionPurgeJob} (physical cleanup of resources past their
 * {@code purge_after} deadline). Bound to {@code litetask.retention.purge}.
 *
 * <p>The retention {@code period} itself lives on {@code RetentionProperties} (common-db); this
 * holds only the scheduler knobs. Per the plan §8.1 / §11.1: cron + UTC zone + batch size +
 * max-batches-per-run. The job can be fully disabled (e.g. for a dry-run / shadow period before
 * real purge is switched on - plan §16.1).
 */
@Data
@ConfigurationProperties(prefix = "litetask.retention.purge")
public class RetentionPurgeProperties {

    /** Master switch. When false the scheduled entry point returns immediately. */
    private boolean enabled = true;

    /**
     * Dry-run mode (plan §16.1 step 8 -> 9). When true the job runs on schedule but ONLY logs the
     * expired-row backlog per resource type - it deletes nothing. Defaults to {@code true} so a first
     * deployment cannot physically purge anything until an operator has reviewed the backlog (the
     * {@code /internal/api/v1/retention/purge/backlog} endpoint or these dry-run logs) and explicitly
     * set {@code litetask.retention.purge.dry-run=false}. Once real purge is enabled this should be
     * flipped to false so the job actually claims and deletes.
     */
    private boolean dryRun = true;

    /**
     * Spring cron for the daily purge run. Default 03:17 UTC (off the top of the hour to avoid the
     * fleet-wide synchronization that {@code 0 0 3 * * *} would cause).
     */
    private String cron = "0 17 3 * * *";

    /** Timezone for the cron expression. Defaults to UTC so the deadline is stable. */
    private String zone = "UTC";

    /**
     * How many expired aggregates one batch transaction claims and purges. Each batch is one
     * transaction: on failure the whole batch rolls back (no half aggregate).
     */
    private int batchSize = 100;

    /** Maximum batches a single scheduled run will execute before yielding. */
    private int maxBatchesPerRun = 20;
}
