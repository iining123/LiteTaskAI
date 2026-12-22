package com.litetask.ai.rag;

import com.litetask.ai.rag.infrastructure.RagIndexJobMapper;
import com.litetask.ai.rag.infrastructure.RagLifecycleStateMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Bounded TTL cleanup for RAG operational metadata.
 *
 * <p>{@code rag_index_jobs} and {@code resource_lifecycle_state} deliberately use independent
 * retention periods. Only terminal index jobs are eligible; FAILED/STARTED rows remain available to
 * the retry compensator. Lifecycle watermarks default to a longer TTL so they outlive the business
 * recovery window and continue rejecting delayed, older events.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagOperationsCleanupJob {

    private final RagIndexJobMapper indexJobMapper;
    private final RagLifecycleStateMapper lifecycleStateMapper;
    private final RagProperties properties;
    private final Clock clock;

    /**
     * Scheduled TTL cleanup (default every hour, {@code litetask.ai.rag.operations-cleanup-delay-ms}):
     * deletes terminal index jobs older than the index-job TTL and lifecycle watermarks older than
     * the lifecycle-state TTL, in bounded batches per run so a pass never monopolizes the database.
     * Non-terminal (FAILED/STARTED) jobs are untouched and remain visible to the retry compensator.
     */
    @Scheduled(fixedDelayString = "${litetask.ai.rag.operations-cleanup-delay-ms:3600000}")
    public void cleanupExpired() {
        int batchSize = positive(properties.getOperationsCleanupBatchSize(), 500);
        int maxBatches = positive(properties.getOperationsCleanupMaxBatchesPerRun(), 20);
        Instant now = clock.instant();

        int jobs = deleteExpiredJobs(now, batchSize, maxBatches);
        int states = deleteExpiredStates(now, batchSize, maxBatches);
        if (jobs > 0 || states > 0) {
            log.info("rag operational TTL cleanup indexJobs={} lifecycleStates={} indexJobTtl={} lifecycleStateTtl={}",
                    jobs, states, properties.getIndexJobTtl(), properties.getLifecycleStateTtl());
        }
    }

    private int deleteExpiredJobs(Instant now, int batchSize, int maxBatches) {
        Duration ttl = validTtl(properties.getIndexJobTtl(), Duration.ofDays(30));
        LocalDateTime cutoff = LocalDateTime.ofInstant(now.minus(ttl), ZoneOffset.UTC);
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            int deleted = indexJobMapper.deleteExpiredTerminal(cutoff, batchSize);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    private int deleteExpiredStates(Instant now, int batchSize, int maxBatches) {
        Duration ttl = validTtl(properties.getLifecycleStateTtl(), Duration.ofDays(90));
        Instant cutoff = now.minus(ttl);
        int total = 0;
        for (int batch = 0; batch < maxBatches; batch++) {
            int deleted = lifecycleStateMapper.deleteExpired(cutoff, batchSize);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static Duration validTtl(Duration value, Duration fallback) {
        return value == null || value.isZero() || value.isNegative() ? fallback : value;
    }
}
