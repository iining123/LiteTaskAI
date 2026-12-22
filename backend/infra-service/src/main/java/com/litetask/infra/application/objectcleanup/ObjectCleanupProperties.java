package com.litetask.infra.application.objectcleanup;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Tuning for {@link ObjectCleanupJob} and {@link ObjectCleanupService}, bound to
 * {@code litetask.retention.object-cleanup} (plan §11.1 Infra block).
 *
 * <p>{@link #isEnabled} is the staged-rollout master switch (plan §16.1 step 10 "最后启用 Infra
 * ObjectCleanupJob" / §16.3 "关闭 ... object cleanup"). It defaults to {@code false} via
 * {@code application.yml} ({@code enabled: ${LITETASK_RETENTION_OBJECT_CLEANUP_ENABLED:false}}), and
 * the service / transaction-service / job beans are {@code @ConditionalOnProperty(...enabled=true)},
 * so the whole subsystem is absent from the context until an operator opts in - including in tests
 * that do not set the flag (the OpenAPI and smoke-test contexts then need no mock for the new mapper
 * and never run the scheduler).
 *
 * <p>The scheduler's own fixed-delay ({@code delay-ms}) is read directly by the
 * {@code @Scheduled(fixedDelayString = "${litetask.retention.object-cleanup.delay-ms:30000}")}
 * placeholder and is therefore NOT duplicated here.
 */
@Data
@ConfigurationProperties(prefix = "litetask.retention.object-cleanup")
public class ObjectCleanupProperties {

    /** Master switch. When false the service/tx/job beans are not even created (conditional). */
    private boolean enabled = false;

    /** How many tasks one batch claims and processes. Each task does one S3 delete (network I/O). */
    private int batchSize = 50;

    /** Max delete attempts before a task enters DEAD. retry_count starts at 0; first failure -> 1. */
    private int maxRetries = 10;

    /** Lease held while PROCESSING; an instance that dies is reclaimed once the lease expires. */
    private Duration leaseDuration = Duration.ofMinutes(5);

    /** Base delay for exponential backoff: next_retry = now + min(base * 2^retryCount, max). */
    private long backoffBaseMs = 30_000L;

    /** Cap for the exponential backoff delay. */
    private long backoffMaxMs = 3_600_000L;

    /** Max batches one scheduled run executes before yielding (drains a backlog faster). */
    private int maxBatchesPerRun = 4;

    /**
     * Fixed delay between expiry-scanner runs (plan §9.5, blocking issue #1). The scanner enqueues
     * cleanup tasks for independently-deleted assets whose 30-day {@code purge_after} has elapsed -
     * closing the gap where a file/document deleted on its own (not under a purged parent) would
     * otherwise never get a cleanup task. It only inserts tasks (no S3 call), so a short interval is
     * cheap; 5 min keeps the expired-asset backlog from growing unbounded between drains.
     */
    private long expiryScanMs = 300_000L;
}
