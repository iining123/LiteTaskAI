package com.litetask.ai.rag;

import com.litetask.ai.rag.infrastructure.RagIndexJobMapper;
import com.litetask.ai.rag.infrastructure.RagLifecycleStateMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagOperationsCleanupJobTest {

    @Test
    void usesIndependentTtlsAndDrainsBoundedBatches() {
        RagIndexJobMapper jobs = mock(RagIndexJobMapper.class);
        RagLifecycleStateMapper states = mock(RagLifecycleStateMapper.class);
        RagProperties properties = new RagProperties();
        properties.setIndexJobTtl(Duration.ofDays(7));
        properties.setLifecycleStateTtl(Duration.ofDays(45));
        properties.setOperationsCleanupBatchSize(2);
        properties.setOperationsCleanupMaxBatchesPerRun(3);
        Instant now = Instant.parse("2026-07-21T00:00:00Z");
        LocalDateTime jobCutoff = LocalDateTime.ofInstant(now.minus(Duration.ofDays(7)), ZoneOffset.UTC);
        Instant stateCutoff = now.minus(Duration.ofDays(45));
        when(jobs.deleteExpiredTerminal(jobCutoff, 2)).thenReturn(2, 1);
        when(states.deleteExpired(stateCutoff, 2)).thenReturn(0);

        new RagOperationsCleanupJob(jobs, states, properties, Clock.fixed(now, ZoneOffset.UTC))
                .cleanupExpired();

        verify(jobs, org.mockito.Mockito.times(2)).deleteExpiredTerminal(jobCutoff, 2);
        verify(states).deleteExpired(stateCutoff, 2);
    }

    @Test
    void stopsAtConfiguredBatchLimit() {
        RagIndexJobMapper jobs = mock(RagIndexJobMapper.class);
        RagLifecycleStateMapper states = mock(RagLifecycleStateMapper.class);
        RagProperties properties = new RagProperties();
        properties.setOperationsCleanupBatchSize(1);
        properties.setOperationsCleanupMaxBatchesPerRun(2);
        Instant now = Instant.parse("2026-07-21T00:00:00Z");
        when(jobs.deleteExpiredTerminal(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(1))).thenReturn(1);
        when(states.deleteExpired(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(1))).thenReturn(1);

        new RagOperationsCleanupJob(jobs, states, properties, Clock.fixed(now, ZoneOffset.UTC))
                .cleanupExpired();

        verify(jobs, org.mockito.Mockito.times(2)).deleteExpiredTerminal(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(1));
        verify(states, org.mockito.Mockito.times(2)).deleteExpired(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(1));
    }
}
