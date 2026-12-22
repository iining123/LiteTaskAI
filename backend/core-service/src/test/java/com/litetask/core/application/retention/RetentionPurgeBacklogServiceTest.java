package com.litetask.core.application.retention;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.core.dto.response.PurgeBacklogResponse;
import com.litetask.core.infrastructure.mapper.RetentionPurgeMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link RetentionPurgeBacklogService}: the dry-run backlog report aggregates the
 * per-resource-type expired-row counts from {@link RetentionPurgeMapper} (plan §16.2).
 */
class RetentionPurgeBacklogServiceTest {

    private RetentionPurgeMapper retentionPurgeMapper;
    private RetentionClock retentionClock;
    private RetentionPurgeBacklogService service;

    private static final Instant NOW = Instant.parse("2026-02-20T03:17:00Z");

    @BeforeEach
    void setUp() {
        retentionPurgeMapper = mock(RetentionPurgeMapper.class);
        retentionClock = mock(RetentionClock.class);
        when(retentionClock.now()).thenReturn(NOW);
        service = new RetentionPurgeBacklogService(retentionPurgeMapper, retentionClock);
    }

    @Test
    void backlog_aggregatesAllResourceTypes() {
        when(retentionPurgeMapper.countExpiredWorkspaces(NOW)).thenReturn(1L);
        when(retentionPurgeMapper.countExpiredProjects(NOW)).thenReturn(2L);
        when(retentionPurgeMapper.countExpiredIssues(NOW)).thenReturn(3L);
        when(retentionPurgeMapper.countExpiredComments(NOW)).thenReturn(4L);
        when(retentionPurgeMapper.countExpiredStates(NOW)).thenReturn(5L);
        when(retentionPurgeMapper.countExpiredLabels(NOW)).thenReturn(6L);

        PurgeBacklogResponse response = service.backlog();

        assertEquals(1L, response.workspaces());
        assertEquals(2L, response.projects());
        assertEquals(3L, response.issues());
        assertEquals(4L, response.comments());
        assertEquals(5L, response.states());
        assertEquals(6L, response.labels());
        assertEquals(NOW, response.now());
    }
}
