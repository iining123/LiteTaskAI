package com.litetask.ai.rag;

import com.litetask.ai.rag.infrastructure.RagLifecycleStateMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Version guard + scope-active check (task card F #5, #6). The state service must accept a lifecycle
 * event only when its version is newer than the stored one (out-of-order / duplicate events are
 * ignored), and the index guard must report a scope as indexable unless an ancestor is non-ACTIVE.
 */
class RagLifecycleStateServiceTest {

    private RagLifecycleStateMapper mapper;
    private RagLifecycleStateService service;

    private final UUID issueId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        mapper = mock(RagLifecycleStateMapper.class);
        service = new RagLifecycleStateService(mapper);
    }

    @Test
    void applyIfNewer_appliesWhenUpsertSucceeds() {
        when(mapper.upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(3L), eq("DELETED"), any())).thenReturn(1);

        boolean applied = service.applyIfNewer("Issue", issueId, workspaceId, projectId, 3L, "DELETED");

        assertThat(applied).isTrue();
        verify(mapper).upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(3L), eq("DELETED"), any());
    }

    @Test
    void applyIfNewer_ignoresOutOfOrderOrDuplicateEvent() {
        // upsert returns 0 -> the stored version is >= the event's (out-of-order or duplicate).
        when(mapper.upsertIfNewer(any(), any(), any(), any(), anyLong(), any(), any())).thenReturn(0);

        boolean applied = service.applyIfNewer("Issue", issueId, workspaceId, projectId, 2L, "DELETED");

        assertThat(applied).isFalse();
    }

    @Test
    void applyIfNewer_normalizesResourceTypeAndOperation() {
        // "Issue" -> "ISSUE"; "RESTORED" -> "ACTIVE".
        service.applyIfNewer("Issue", issueId, workspaceId, projectId, 1L, "Restored");
        verify(mapper).upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(1L), eq("ACTIVE"), any());
    }

    @Test
    void applyIfNewer_rejectsUnknownResourceType() {
        boolean applied = service.applyIfNewer("Comment", UUID.randomUUID(), null, null, 1L, "DELETED");
        assertThat(applied).isFalse();
        verify(mapper, never()).upsertIfNewer(any(), any(), any(), any(), anyLong(), any(), any());
    }

    @Test
    void applyAndCheckAuthority_authoritativeWhenUpsertApplies() {
        // Newer/first event: the upsert applies (returns 1) -> authoritative; findById is not needed.
        when(mapper.upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(3L), eq("DELETED"), any())).thenReturn(1);

        boolean authoritative = service.applyAndCheckAuthority("Issue", issueId, workspaceId, projectId, 3L, "DELETED");

        assertThat(authoritative).isTrue();
        verify(mapper, never()).findById(any(), any());
    }

    @Test
    void applyAndCheckAuthority_authoritativeOnRetry() {
        // Retry (same version, a previous attempt failed): upsert is a no-op (returns 0); findById
        // returns the stored version == the event's -> authoritative (re-run the idempotent side effect).
        when(mapper.upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(2L), eq("DELETED"), any())).thenReturn(0);
        com.litetask.ai.rag.domain.RagLifecycleStateEntity stored = new com.litetask.ai.rag.domain.RagLifecycleStateEntity();
        stored.setLifecycleVersion(2L);
        when(mapper.findById(eq("ISSUE"), eq(issueId))).thenReturn(stored);

        boolean authoritative = service.applyAndCheckAuthority("Issue", issueId, workspaceId, projectId, 2L, "DELETED");

        assertThat(authoritative).isTrue();
    }

    @Test
    void applyAndCheckAuthority_notAuthoritativeWhenSuperseded() {
        // Stale event (a newer v4 has superseded): upsert no-op; findById returns stored v4 > event v2.
        when(mapper.upsertIfNewer(eq("ISSUE"), eq(issueId), eq(workspaceId), eq(projectId),
                eq(2L), eq("DELETED"), any())).thenReturn(0);
        com.litetask.ai.rag.domain.RagLifecycleStateEntity stored = new com.litetask.ai.rag.domain.RagLifecycleStateEntity();
        stored.setLifecycleVersion(4L);
        when(mapper.findById(eq("ISSUE"), eq(issueId))).thenReturn(stored);

        boolean authoritative = service.applyAndCheckAuthority("Issue", issueId, workspaceId, projectId, 2L, "DELETED");

        assertThat(authoritative).isFalse();
    }

    @Test
    void applyAndCheckAuthority_rejectsUnknownResourceType() {
        assertThat(service.applyAndCheckAuthority("Comment", UUID.randomUUID(), null, null, 1L, "DELETED")).isFalse();
        verify(mapper, never()).upsertIfNewer(any(), any(), any(), any(), anyLong(), any(), any());
        verify(mapper, never()).findById(any(), any());
    }

    @Test
    void isScopeActive_trueWhenNoAncestorNonActive() {
        when(mapper.countNonActiveInScope(workspaceId, projectId, issueId)).thenReturn(0);
        assertThat(service.isScopeActive(workspaceId, projectId, issueId)).isTrue();
    }

    @Test
    void isScopeActive_falseWhenAncestorDeleted() {
        // The issue was deleted -> a stale index job for a comment under it must not write.
        when(mapper.countNonActiveInScope(workspaceId, projectId, issueId)).thenReturn(1);
        assertThat(service.isScopeActive(workspaceId, projectId, issueId)).isFalse();
    }

    @Test
    void operationToState_mappings() {
        // DELETED -> DELETED, RESTORED -> ACTIVE, PURGED -> PURGED.
        when(mapper.upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("DELETED"), any())).thenReturn(1);
        service.applyIfNewer("Issue", issueId, workspaceId, projectId, 1L, "DELETED");
        verify(mapper).upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("DELETED"), any());

        when(mapper.upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("PURGED"), any())).thenReturn(1);
        service.applyIfNewer("Issue", issueId, workspaceId, projectId, 2L, "PURGED");
        verify(mapper).upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("PURGED"), any());

        when(mapper.upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("ACTIVE"), any())).thenReturn(1);
        service.applyIfNewer("Issue", issueId, workspaceId, projectId, 3L, "RESTORED");
        verify(mapper).upsertIfNewer(any(), any(), any(), any(), anyLong(), eq("ACTIVE"), any());
    }
}
