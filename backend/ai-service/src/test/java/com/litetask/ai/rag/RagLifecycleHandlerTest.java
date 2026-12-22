package com.litetask.ai.rag;

import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link RagLifecycleHandler} dispatch (task card F #4, #7, #12): DELETED -> scope delete,
 * RESTORED -> scope reindex, PURGED -> scope delete + conversation cleanup. A stale event (version
 * strictly older than the stored one) is skipped; a retry of the current event (same version, a
 * previous attempt failed) re-runs the idempotent side effect - the lost-side-effect bug fix.
 */
class RagLifecycleHandlerTest {

    private RagLifecycleStateService lifecycleStateService;
    private RagRecordMaintenanceRepository maintenance;
    private RagReindexService reindexService;
    private AiConversationCleanupService conversationCleanup;
    private RagLifecycleHandler handler;

    private final UUID issueId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID actorId = UUID.randomUUID();
    private final UUID eventId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        lifecycleStateService = mock(RagLifecycleStateService.class);
        maintenance = mock(RagRecordMaintenanceRepository.class);
        reindexService = mock(RagReindexService.class);
        conversationCleanup = mock(AiConversationCleanupService.class);
        handler = new RagLifecycleHandler(lifecycleStateService, maintenance, reindexService, conversationCleanup);
        // By default the event is authoritative (newer/first/retry); the superseded and retry tests
        // override this.
        when(lifecycleStateService.applyAndCheckAuthority(any(), any(), any(), any(), anyLong(), any())).thenReturn(true);
    }

    @Test
    void deleted_issue_dispatchesIssueScopeDelete() {
        handler.handle(event("Issue", issueId, "DELETED", 1L));

        verify(maintenance).deleteIssueScopeIfCurrent(issueId, 1L);
        verify(maintenance, never()).deleteByProjectIfCurrent(any(), anyLong());
        verifyNoInteractions(conversationCleanup);
    }

    @Test
    void deleted_project_dispatchesProjectScopeDelete() {
        handler.handle(event("Project", projectId, "DELETED", 1L));

        verify(maintenance).deleteByProjectIfCurrent(projectId, 1L);
        verify(maintenance, never()).deleteIssueScopeIfCurrent(any(), anyLong());
    }

    @Test
    void deleted_workspace_dispatchesWorkspaceScopeDelete() {
        handler.handle(event("Workspace", workspaceId, "DELETED", 1L));

        verify(maintenance).deleteByWorkspaceIfCurrent(workspaceId, 1L);
    }

    @Test
    void restored_issue_dispatchesIssueScopeReindexWithActorId() {
        handler.handle(event("Issue", issueId, "RESTORED", 2L));

        // Issue scope reindex rebuilds the issue AND its comments (req #7), passing the event's
        // actorId AND lifecycleVersion (blocking issue #2: version guard).
        verify(reindexService).reindexIssueScope(issueId, projectId, workspaceId, actorId, 2L);
    }

    @Test
    void restored_project_dispatchesProjectReindexCoreWithActorId() {
        handler.handle(event("Project", projectId, "RESTORED", 2L));

        verify(reindexService).reindexProjectCore(projectId, actorId, 2L);
    }

    @Test
    void purged_issue_dispatchesScopeDeleteAndConversationCleanup() {
        handler.handle(event("Issue", issueId, "PURGED", 3L));

        // Idempotent scope delete (vectors usually already gone) + conversation cleanup (req #12).
        verify(maintenance).deleteIssueScopeIfCurrent(issueId, 3L);
        verify(conversationCleanup).cleanupPurged("ISSUE", issueId);
    }

    @Test
    void outOfOrderEvent_isIgnored_noScopeOp() {
        // A delete v2 arriving after a restore v3 -> applyAndCheckAuthority returns false (a newer
        // event already superseded) so the side effect is skipped - the stale delete cannot wipe the
        // restored vectors.
        when(lifecycleStateService.applyAndCheckAuthority(any(), any(), any(), any(), eq(2L), any())).thenReturn(false);

        handler.handle(event("Issue", issueId, "DELETED", 2L));

        verify(maintenance, never()).deleteIssueScopeIfCurrent(any(), anyLong());
        verifyNoInteractions(reindexService);
        verifyNoInteractions(conversationCleanup);
    }

    @Test
    void supersededRestoredEvent_skipsReindex_noScopeOp() {
        // A restore v3 whose authority check fails because a newer delete v4 landed concurrently ->
        // the reindex side effect is skipped (the index-guard would also catch it, but the handler
        // must not even start the stale reindex).
        when(lifecycleStateService.applyAndCheckAuthority(any(), any(), any(), any(), eq(3L), any())).thenReturn(false);

        handler.handle(event("Issue", issueId, "RESTORED", 3L));

        verify(reindexService, never()).reindexIssueScope(any(), any(), any(), any(), anyLong());
        verify(maintenance, never()).deleteIssueScopeIfCurrent(any(), anyLong());
        verifyNoInteractions(conversationCleanup);
    }

    @Test
    void retryOfCurrentVersion_reRunsIdempotentSideEffect() {
        // A retry carries the same version as the stored one (a previous attempt failed). It is still
        // authoritative (stored == version after the no-op upsert), so the idempotent scope delete
        // re-runs instead of being skipped as a "duplicate" - this is the lost-side-effect bug fix.
        when(lifecycleStateService.applyAndCheckAuthority(any(), any(), any(), any(), eq(2L), any())).thenReturn(true);

        handler.handle(event("Issue", issueId, "DELETED", 2L));

        verify(maintenance).deleteIssueScopeIfCurrent(issueId, 2L);
    }

    @Test
    void purged_project_dispatchesProjectScopeDeleteAndConversationCleanup() {
        handler.handle(event("Project", projectId, "PURGED", 5L));

        verify(maintenance).deleteByProjectIfCurrent(projectId, 5L);
        verify(conversationCleanup).cleanupPurged("PROJECT", projectId);
    }

    private RagLifecycleEvent event(String resourceType, UUID resourceId, String operation, long version) {
        return new RagLifecycleEvent(eventId, resourceType, resourceId, workspaceId, projectId,
                null, actorId, operation, version);
    }
}
