package com.litetask.core.application.retention;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.core.dto.response.PurgeBacklogResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.slf4j.MDC;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RetentionPurgeJob}: the scheduler-loop logic across the six purge levels
 * (Workspace -> Project -> Issue -> Comment -> State -> Label), max batches, stop-on-empty,
 * stop-on-failure (later levels skipped), disabled, and the jobTraceId MDC lifecycle.
 *
 * <p>All {@code purge*Batch} methods return 0 by default (Mockito default for {@code int}), so an
 * unstubbed level claims nothing and the level loops exactly one empty batch before breaking.
 */
class RetentionPurgeJobTest {

    private RetentionPurgeBatchService batchService;
    private RetentionClock retentionClock;
    private RetentionPurgeProperties properties;
    private RetentionPurgeBacklogService backlogService;
    private RetentionPurgeJob job;

    private static final Instant NOW = Instant.parse("2026-02-20T03:17:00Z");

    @BeforeEach
    void setUp() {
        batchService = mock(RetentionPurgeBatchService.class);
        retentionClock = mock(RetentionClock.class);
        backlogService = mock(RetentionPurgeBacklogService.class);
        when(retentionClock.now()).thenReturn(NOW);

        properties = new RetentionPurgeProperties();
        properties.setEnabled(true);
        properties.setDryRun(false); // real purge (the default is dry-run=true for launch safety)
        properties.setBatchSize(5);
        properties.setMaxBatchesPerRun(3);

        job = new RetentionPurgeJob(batchService, retentionClock, properties, backlogService);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void runPurge_disabled_returnsImmediatelyWithoutCallingBatchService() {
        properties.setEnabled(false);

        job.runPurge();

        verifyNoInteractions(batchService);
        // MDC must still be untouched (disabled returns before setting it).
        assertNull(MDC.get("jobTraceId"));
    }

    @Test
    void runPurge_dryRun_logsBacklogAndPurgesNothing() {
        // Dry-run (plan §16.1 step 8): the job logs the expired-row backlog and deletes nothing.
        properties.setDryRun(true);
        when(backlogService.backlog()).thenReturn(
                new PurgeBacklogResponse(1, 2, 3, 4, 5, 6, NOW));

        job.runPurge();

        verify(backlogService).backlog();
        verifyNoInteractions(batchService); // nothing purged in dry-run
        assertNull(MDC.get("jobTraceId"));
    }

    @Test
    void runPurge_allLevelsEmpty_eachLevelRunsOneEmptyBatchAndClearsMdc() {
        // All purge* methods return 0 by default -> each level does one empty batch and breaks.
        job.runPurge();

        verify(batchService).purgeWorkspaceBatch(NOW);
        verify(batchService).purgeProjectBatch(NOW);
        verify(batchService).purgeIssueBatch(eq(NOW), eq(5));
        verify(batchService).purgeCommentBatch(eq(NOW), eq(5));
        verify(batchService).purgeStateBatch(eq(NOW), eq(5));
        verify(batchService).purgeLabelBatch(eq(NOW), eq(5));
        assertNull(MDC.get("jobTraceId"));
        assertNull(MDC.get("traceId"));
    }

    @Test
    void runPurge_issueLevelHasWork_runsBatchesUntilEmptyThenContinuesToLaterLevels() {
        // Issue level: 2 full batches then an empty one. Other levels return 0 (default).
        when(batchService.purgeIssueBatch(eq(NOW), anyInt())).thenReturn(5, 5, 0);

        job.runPurge();

        // Issue level called 3 times (2 full + 1 empty that breaks the loop).
        verify(batchService, times(3)).purgeIssueBatch(eq(NOW), eq(5));
        // Earlier levels ran (one empty batch each)...
        verify(batchService).purgeWorkspaceBatch(NOW);
        verify(batchService).purgeProjectBatch(NOW);
        // ...and later levels ran too (one empty batch each - the run did NOT stop).
        verify(batchService).purgeCommentBatch(eq(NOW), eq(5));
        verify(batchService).purgeLabelBatch(eq(NOW), eq(5));
    }

    @Test
    void runPurge_workspaceLevelHitsMaxBatches_otherLevelsStillRun() {
        // Workspace returns 1 each batch -> hits maxBatchesPerRun (3). batchSize is ignored for roots.
        when(batchService.purgeWorkspaceBatch(NOW)).thenReturn(1, 1, 1);

        job.runPurge();

        verify(batchService, times(3)).purgeWorkspaceBatch(NOW);
        // Later levels still run (each one empty batch).
        verify(batchService).purgeProjectBatch(NOW);
        verify(batchService).purgeIssueBatch(eq(NOW), eq(5));
    }

    @Test
    void runPurge_failureInALevel_stopsRunAndSkipsLaterLevels() {
        // Issue level's first batch throws -> run stops; Comment/State/Label never called.
        when(batchService.purgeIssueBatch(eq(NOW), anyInt()))
                .thenThrow(new RuntimeException("simulated mid-aggregate failure"));

        // The job must NOT re-throw; it logs, stops, and the batch transaction already rolled back.
        assertDoesNotThrow(() -> job.runPurge());

        verify(batchService).purgeWorkspaceBatch(NOW);            // ran (before the failure)
        verify(batchService).purgeProjectBatch(NOW);              // ran (before the failure)
        verify(batchService).purgeIssueBatch(eq(NOW), eq(5));     // ran and failed
        verify(batchService, never()).purgeCommentBatch(eq(NOW), anyInt()); // skipped
        verify(batchService, never()).purgeStateBatch(eq(NOW), anyInt());   // skipped
        verify(batchService, never()).purgeLabelBatch(eq(NOW), anyInt());   // skipped
        assertNull(MDC.get("jobTraceId"), "MDC must be cleared even when a batch fails");
    }

    @Test
    void runPurge_setsJobTraceIdInMdcDuringBatch_andClearsAfter() {
        AtomicReference<String> jobTraceDuringBatch = new AtomicReference<>();
        AtomicReference<String> traceDuringBatch = new AtomicReference<>();
        when(batchService.purgeWorkspaceBatch(NOW)).thenAnswer((InvocationOnMock inv) -> {
            jobTraceDuringBatch.set(MDC.get("jobTraceId"));
            traceDuringBatch.set(MDC.get("traceId"));
            return 0;
        });

        job.runPurge();

        // The job set a jobTraceId (and mirrored it under "traceId") before delegating to the batch.
        assertNotNull(jobTraceDuringBatch.get(), "jobTraceId must be in MDC while the batch runs");
        assertEquals(jobTraceDuringBatch.get(), traceDuringBatch.get(),
                "traceId must mirror jobTraceId so it shows in the standard log pattern");
        // ... and cleared it afterwards.
        assertNull(MDC.get("jobTraceId"));
        assertNull(MDC.get("traceId"));
    }

    @Test
    void runPurge_mdcClearedEvenWhenClockThrows() {
        when(retentionClock.now()).thenThrow(new IllegalStateException("clock broken"));

        assertDoesNotThrow(() -> job.runPurge());

        assertNull(MDC.get("jobTraceId"), "finally must clear MDC even on an unexpected exception");
    }
}
