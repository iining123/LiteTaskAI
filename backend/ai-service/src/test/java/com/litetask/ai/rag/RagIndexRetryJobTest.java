package com.litetask.ai.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.rag.domain.RagIndexJobEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0 retry compensation: FAILED jobs under their retry budget are re-run via the retry* entry
 * points (no new job row), and a job that has exhausted its budget is marked DEAD rather than
 * retried forever.
 */
class RagIndexRetryJobTest {

    private RagIndexJobService indexJobService;
    private RagIndexService ragIndexService;
    private RagIndexRetryJob job;

    @BeforeEach
    void setUp() {
        indexJobService = mock(RagIndexJobService.class);
        ragIndexService = mock(RagIndexService.class);
        job = new RagIndexRetryJob(indexJobService, ragIndexService, new ObjectMapper());
    }

    @Test
    void failedIssueJobRetriedViaRetryEntryPoint() {
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 1, null);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        job.retryFailedJobs();

        verify(indexJobService).markRetrying(entity.getId());
        verify(ragIndexService).retryIndexIssue(eq(entity.getId()), any(), any(), any(), any(), any());
    }

    @Test
    void failedCommentJobRetriesWithIssueIdFromContext() {
        UUID issueId = UUID.randomUUID();
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.COMMENT, RagIndexJobService.JOB_INDEX, 0,
                "{\"issueId\":\"" + issueId + "\"}");
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(ragIndexService.retryIndexComment(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        job.retryFailedJobs();

        verify(ragIndexService).retryIndexComment(eq(entity.getId()), any(), any(), any(), any(), eq(issueId), any());
    }

    @Test
    void failedDeleteJobRetriedViaRetryDelete() {
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_DELETE, 0, null);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(ragIndexService.retryDeleteSource(any(), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        job.retryFailedJobs();

        verify(ragIndexService).retryDeleteSource(eq(entity.getId()), any(), eq(RagSourceType.ISSUE), any());
    }

    @Test
    void exhaustedBudgetMarkedDead() {
        // Real listRetryable() only returns FAILED jobs with retryCount < MAX_RETRY (i.e. 4 here).
        // markRetrying() bumps it to 5 (MAX_RETRY) and returns that fresh count; the failed retry
        // must then go DEAD. This exercises the genuine 4->5 boundary the stale-snapshot bug hid.
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 4, null);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(indexJobService.markRetrying(entity.getId())).thenReturn(5);
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("still down")));

        job.retryFailedJobs();

        verify(indexJobService).markDead(eq(entity.getId()), any());
    }

    @Test
    void fourthAttemptFailureNotMarkedDead() {
        // retryCount 4 -> markRetrying returns 5? No: 4 is the last retryable value; markRetrying
        // returns 5 only at the boundary. Here retryCount 3 -> markRetrying returns 4 (still under
        // MAX_RETRY=5), so a failed retry must NOT go DEAD yet.
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 3, null);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(indexJobService.markRetrying(entity.getId())).thenReturn(4);
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("transient")));

        job.retryFailedJobs();

        verify(indexJobService, never()).markDead(any(), any());
    }

    @Test
    void underBudgetFailureNotMarkedDead() {
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 1, null);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(indexJobService.markRetrying(entity.getId())).thenReturn(2);
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("transient")));

        job.retryFailedJobs();

        verify(indexJobService, never()).markDead(any(), any());
        verify(indexJobService).fail(eq(entity.getId()),
                eq(AiErrorCode.AI_RAG_EMBEDDING_FAILED.name()), eq("transient"));
    }

    @Test
    void synchronousWorkspaceCoreFailureReturnsJobToFailedForNextScheduledRetry() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        java.util.Map<String, Object> ctxMap = new java.util.LinkedHashMap<>();
        ctxMap.put("actorId", UUID.randomUUID().toString());
        ctxMap.put("lifecycleType", RagLifecycleStateService.RESOURCE_WORKSPACE);
        ctxMap.put("lifecycleResourceId", workspaceId.toString());
        ctxMap.put("lifecycleVersion", 2L);
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), workspaceId, projectId,
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 1,
                new ObjectMapper().writeValueAsString(ctxMap));
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(indexJobService.markRetrying(entity.getId())).thenReturn(2);
        // Workspace retry resolves the bulk Core context synchronously before it can return its
        // CompletableFuture. This is the path that previously stranded the row in STARTED.
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("core-service unavailable"));

        job.retryFailedJobs();

        verify(indexJobService).fail(eq(entity.getId()),
                eq(AiErrorCode.AI_RAG_EMBEDDING_FAILED.name()), eq("core-service unavailable"));
        verify(indexJobService, never()).markDead(any(), any());
    }

    @Test
    void actorIdRestoredToMdcDuringIssueRetry() {
        // The compensator runs on a scheduled thread with empty MDC; it must restore the actor
        // persisted in the job context so the AiCoreClient callback authenticates as the original
        // user instead of NPEing on userId.toString().
        UUID actorId = UUID.randomUUID();
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 1,
                "{\"actorId\":\"" + actorId + "\"}");
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        when(indexJobService.markRetrying(entity.getId())).thenReturn(2);
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    // The retry runs on the RAG executor; assert here that MDC userId was restored
                    // by the compensator around the doRetry().join() call.
                    org.junit.jupiter.api.Assertions.assertEquals(actorId.toString(),
                            org.slf4j.MDC.get("userId"));
                    return CompletableFuture.completedFuture(null);
                });

        job.retryFailedJobs();

        // MDC must be cleared again after the retry block (no leak onto the scheduler thread).
        org.junit.jupiter.api.Assertions.assertNull(org.slf4j.MDC.get("userId"));
    }

    @Test
    void workspaceScopedIssueJobRetriesWithGuard() throws Exception {
        // Blocking issues #2 + #3 retry: a workspace-restore ISSUE job persists ONLY the LifecycleGuard
        // (type/resourceId/version - plan §3.6, no business content); the retry routes to retryIndexIssue
        // WITH the guard (which re-fetches content via the bulk workspace context + re-checks the version).
        UUID workspaceId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        java.util.Map<String, Object> ctxMap = new java.util.LinkedHashMap<>();
        ctxMap.put("actorId", UUID.randomUUID().toString());
        ctxMap.put("lifecycleType", RagLifecycleStateService.RESOURCE_WORKSPACE);
        ctxMap.put("lifecycleResourceId", workspaceId.toString());
        ctxMap.put("lifecycleVersion", 2L);
        String context = new ObjectMapper().writeValueAsString(ctxMap);
        RagIndexJobEntity entity = failedJob(UUID.randomUUID(), workspaceId, projectId,
                RagSourceType.ISSUE, RagIndexJobService.JOB_INDEX, 1, context);
        when(indexJobService.listRetryable(any(Integer.class), any(Integer.class))).thenReturn(List.of(entity));
        when(indexJobService.listStuck(any(), any(Integer.class))).thenReturn(List.of());
        org.mockito.ArgumentCaptor<LifecycleGuard> guardCaptor = org.mockito.ArgumentCaptor.forClass(LifecycleGuard.class);
        when(ragIndexService.retryIndexIssue(any(), any(), any(), any(), any(), guardCaptor.capture()))
                .thenReturn(CompletableFuture.completedFuture(null));

        job.retryFailedJobs();

        // Routed to retryIndexIssue WITH the WORKSPACE guard (re-fetch via bulk context + version check).
        verify(ragIndexService).retryIndexIssue(eq(entity.getId()), any(), eq(workspaceId), eq(projectId),
                any(), any());
        assertThat(guardCaptor.getValue().type()).isEqualTo(RagLifecycleStateService.RESOURCE_WORKSPACE);
        assertThat(guardCaptor.getValue().version()).isEqualTo(2L);
    }

    private RagIndexJobEntity failedJob(UUID jobId, UUID workspaceId, UUID projectId,
                                        RagSourceType sourceType, String jobType, int retryCount, String context) {
        RagIndexJobEntity e = new RagIndexJobEntity();
        e.setId(jobId);
        e.setEventId(UUID.randomUUID());
        e.setWorkspaceId(workspaceId);
        e.setProjectId(projectId);
        e.setSourceType(sourceType.name());
        e.setSourceId(UUID.randomUUID());
        e.setStatus(RagIndexJobService.STATUS_FAILED);
        e.setJobType(jobType);
        e.setRetryCount(retryCount);
        e.setContext(context);
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }
}
