package com.litetask.ai.rag;

import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.dto.RagReindexJobResponse;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * reindex rebuilds Issue, Comment AND Project Document vectors. The Document support (via
 * AiInfraClient) and the real success/fail counting (futures now complete exceptionally) are the
 * regressions under test.
 */
class RagReindexServiceTest {

    private final UUID ws = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    private AiCoreClient aiCoreClient;
    private AiInfraClient aiInfraClient;
    private RagIndexService ragIndexService;
    private RagReindexService reindexService;

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "u@example.com", "U"));
        aiCoreClient = mock(AiCoreClient.class);
        aiInfraClient = mock(AiInfraClient.class);
        ragIndexService = mock(RagIndexService.class);
        when(ragIndexService.indexIssue(any(), any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexComment(any(), any(), any(), any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexDocument(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(aiInfraClient.listProjectDocumentContext(projectId, userId)).thenReturn(List.of());
        reindexService = new RagReindexService(new AiPermissionService(aiCoreClient), aiCoreClient, aiInfraClient, ragIndexService);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void reindexesIssuesCommentsAndDocuments() {
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(true);
        when(aiCoreClient.getProjectContext(projectId, userId))
                .thenReturn(new AiCoreClient.ProjectContext(projectId, ws, "APP"));
        UUID issueId = UUID.randomUUID();
        UUID issueId2 = UUID.randomUUID();
        when(aiCoreClient.listProjectIssueIds(projectId, userId)).thenReturn(List.of(issueId, issueId2));
        UUID commentId = UUID.randomUUID();
        when(aiCoreClient.listProjectCommentRefs(projectId, userId))
                .thenReturn(List.of(new AiCoreClient.CommentRef(commentId, issueId)));
        UUID documentId = UUID.randomUUID();
        AiInfraClient.DocumentRagContext doc = new AiInfraClient.DocumentRagContext(
                documentId, "bucket", "key", "spec.txt", "text/plain");
        when(aiInfraClient.listProjectDocumentContext(projectId, userId)).thenReturn(List.of(doc));

        RagReindexJobResponse response = reindexService.reindex(projectId);

        assertThat(response.total()).isEqualTo(4); // 2 issues + 1 comment + 1 document
        assertThat(response.reindexed()).isEqualTo(4);
        assertThat(response.failed()).isZero();
        assertThat(response.note()).contains("Documents");
        verify(ragIndexService, times(2)).indexIssue(any(), eq(ws), eq(projectId), any(), any());
        verify(ragIndexService, times(1)).indexComment(any(), eq(ws), eq(projectId), eq(commentId), eq(issueId), any());
        verify(ragIndexService, times(1)).indexDocument(any(), eq(ws), eq(projectId), eq(documentId),
                eq("bucket"), eq("key"), eq("spec.txt"), eq("text/plain"), any());
    }

    @Test
    void commentFailureCountedAsFailed() {
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(true);
        when(aiCoreClient.getProjectContext(projectId, userId))
                .thenReturn(new AiCoreClient.ProjectContext(projectId, ws, "APP"));
        when(aiCoreClient.listProjectIssueIds(projectId, userId)).thenReturn(List.of());
        UUID commentId = UUID.randomUUID();
        when(aiCoreClient.listProjectCommentRefs(projectId, userId))
                .thenReturn(List.of(new AiCoreClient.CommentRef(commentId, projectId)));
        // Comment indexing fails — future completes exceptionally, counted as failed.
        when(ragIndexService.indexComment(any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));

        RagReindexJobResponse response = reindexService.reindex(projectId);

        assertThat(response.total()).isEqualTo(1);
        assertThat(response.reindexed()).isZero();
        assertThat(response.failed()).isEqualTo(1);
        verify(ragIndexService, never()).indexIssue(any(), any(), any(), any());
    }

    @Test
    void documentFailureCountedAsFailed() {
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(true);
        when(aiCoreClient.getProjectContext(projectId, userId))
                .thenReturn(new AiCoreClient.ProjectContext(projectId, ws, "APP"));
        when(aiCoreClient.listProjectIssueIds(projectId, userId)).thenReturn(List.of());
        when(aiCoreClient.listProjectCommentRefs(projectId, userId)).thenReturn(List.of());
        UUID documentId = UUID.randomUUID();
        AiInfraClient.DocumentRagContext doc = new AiInfraClient.DocumentRagContext(
                documentId, "bucket", "key", "spec.txt", "text/plain");
        when(aiInfraClient.listProjectDocumentContext(projectId, userId)).thenReturn(List.of(doc));
        when(ragIndexService.indexDocument(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));

        RagReindexJobResponse response = reindexService.reindex(projectId);

        assertThat(response.total()).isEqualTo(1);
        assertThat(response.reindexed()).isZero();
        assertThat(response.failed()).isEqualTo(1);
    }

    // --- lifecycle scope reindex (task card F #8, #9) -----------------------------

    @Test
    void reindexProjectCore_usesExplicitActorIdNotUserContextHolder() {
        // The MQ restore path has no UserContextHolder (common-mq only restores MDC); the core
        // orchestration takes the actorId explicitly. Clearing the holder proves it is not read here.
        UserContextHolder.clear();
        UUID actorId = UUID.randomUUID();
        when(aiCoreClient.getProjectContext(projectId, actorId))
                .thenReturn(new AiCoreClient.ProjectContext(projectId, ws, "APP"));
        when(aiCoreClient.listProjectIssueIds(projectId, actorId)).thenReturn(List.of());
        when(aiCoreClient.listProjectCommentRefs(projectId, actorId)).thenReturn(List.of());
        when(aiInfraClient.listProjectDocumentContext(projectId, actorId)).thenReturn(List.of());

        reindexService.reindexProjectCore(projectId, actorId);

        // All core/infra calls use the explicit actorId, not the request user.
        verify(aiCoreClient).getProjectContext(projectId, actorId);
        verify(aiCoreClient).listProjectIssueIds(projectId, actorId);
    }

    @Test
    void reindexIssueScope_reindexesIssueAndItsComments() {
        UUID issueId = UUID.randomUUID();
        UUID otherIssueId = UUID.randomUUID();
        UUID commentA = UUID.randomUUID();
        UUID commentB = UUID.randomUUID();
        // listProjectCommentRefs returns comments across multiple issues; only the matching issue's
        // comments are reindexed (cross-issue isolation).
        when(aiCoreClient.listProjectCommentRefs(projectId, userId)).thenReturn(List.of(
                new AiCoreClient.CommentRef(commentA, issueId),
                new AiCoreClient.CommentRef(commentB, otherIssueId)));
        when(ragIndexService.indexIssue(any(), eq(ws), eq(projectId), eq(issueId), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexComment(any(), eq(ws), eq(projectId), eq(commentA), eq(issueId), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        int reindexed = reindexService.reindexIssueScope(issueId, projectId, ws, userId, 1L);

        assertThat(reindexed).isEqualTo(2); // the issue + its one comment (not the other issue's)
        verify(ragIndexService).indexIssue(any(), eq(ws), eq(projectId), eq(issueId), any());
        verify(ragIndexService).indexComment(any(), eq(ws), eq(projectId), eq(commentA), eq(issueId), any());
        verify(ragIndexService, never()).indexComment(any(), any(), any(), eq(commentB), any(), any());
    }

    @Test
    void reindexWorkspaceScope_reindexesAllProjectsFromBulkContextWithoutPerProjectMembership() {
        // Blocking issue #3: the workspace restore path must NOT call the per-project membership-gated
        // endpoints. The bulk context carries the FULL issue/comment content, and reindex dispatches
        // it via indexIssueContext/indexCommentContext (no per-issue detail fetch that would 403 for a
        // workspace owner who is not a member of every project). This verifies content is dispatched
        // to the indexer, not just ids.
        UUID actorId = UUID.randomUUID();
        UUID projA = UUID.randomUUID();
        UUID projB = UUID.randomUUID();
        UUID issueA = UUID.randomUUID();
        UUID commentA = UUID.randomUUID();
        UUID docA = UUID.randomUUID();
        UUID docB = UUID.randomUUID();
        AiCoreClient.IssueRagContext issueCtx = new AiCoreClient.IssueRagContext(
                issueA, ws, projA, "APP", 1, "APP-1", "title", "desc", "TODO", "HIGH", List.of(), List.of());
        AiCoreClient.CommentRagContext commentCtx = new AiCoreClient.CommentRagContext(
                commentA, issueA, ws, projA, "APP-1", "title", "author", "content", java.time.LocalDateTime.now());
        AiCoreClient.WorkspaceReindexContext ctx = new AiCoreClient.WorkspaceReindexContext(List.of(
                new AiCoreClient.ProjectReindexContext(projA, ws, "APP", List.of(issueCtx), List.of(commentCtx)),
                new AiCoreClient.ProjectReindexContext(projB, ws, "WEB", List.of(), List.of())
        ));
        when(aiCoreClient.getWorkspaceReindexContext(ws, actorId)).thenReturn(ctx);
        when(aiInfraClient.listWorkspaceDocumentContext(ws, actorId)).thenReturn(List.of(
                new AiInfraClient.WorkspaceDocumentRagContext(docA, projA, "bucket", "keyA", "a.txt", "text/plain"),
                new AiInfraClient.WorkspaceDocumentRagContext(docB, projB, "bucket", "keyB", "b.txt", "text/plain")
        ));
        when(ragIndexService.indexIssueContext(any(), eq(ws), eq(projA), eq(issueCtx), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexCommentContext(any(), eq(ws), eq(projA), eq(commentCtx), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexDocument(any(), eq(ws), eq(projA), eq(docA), eq("bucket"), eq("keyA"),
                eq("a.txt"), eq("text/plain"), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        when(ragIndexService.indexDocument(any(), eq(ws), eq(projB), eq(docB), eq("bucket"), eq("keyB"),
                eq("b.txt"), eq("text/plain"), any()))
                .thenReturn(CompletableFuture.completedFuture(null));

        int reindexed = reindexService.reindexWorkspaceScope(ws, actorId, 1L);

        assertThat(reindexed).isEqualTo(4); // issueA + commentA + docA + docB
        // Content dispatched via the context-based indexers (full IssueRagContext/CommentRagContext).
        verify(ragIndexService).indexIssueContext(any(), eq(ws), eq(projA), eq(issueCtx), any());
        verify(ragIndexService).indexCommentContext(any(), eq(ws), eq(projA), eq(commentCtx), any());
        // The membership-gated per-issue/comment index/fetch paths are NOT called.
        verify(ragIndexService, never()).indexIssue(any(), any(), any(), any());
        verify(ragIndexService, never()).indexComment(any(), any(), any(), any(), any());
        verify(aiCoreClient, never()).getProjectContext(any(), any());
        verify(aiCoreClient, never()).listProjectIssueIds(any(), any());
        verify(aiCoreClient, never()).listProjectCommentRefs(any(), any());
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
        verify(aiCoreClient, never()).getCommentRagContext(any(), any(), any());
        verify(aiInfraClient, never()).listProjectDocumentContext(any(), any());
        // The bulk context endpoints ARE called with the explicit actorId (the restorer).
        verify(aiCoreClient).getWorkspaceReindexContext(ws, actorId);
        verify(aiInfraClient).listWorkspaceDocumentContext(ws, actorId);
        verify(ragIndexService).indexDocument(any(), eq(ws), eq(projA), eq(docA), eq("bucket"), eq("keyA"),
                eq("a.txt"), eq("text/plain"), eq(new LifecycleGuard("WORKSPACE", ws, 1L)));
        verify(ragIndexService).indexDocument(any(), eq(ws), eq(projB), eq(docB), eq("bucket"), eq("keyB"),
                eq("b.txt"), eq("text/plain"), eq(new LifecycleGuard("WORKSPACE", ws, 1L)));
    }

    @Test
    void workspaceContextFailureIsNotReportedAsSuccessfulEmptyRestore() {
        UUID actorId = UUID.randomUUID();
        when(aiCoreClient.getWorkspaceReindexContext(ws, actorId))
                .thenThrow(new IllegalStateException("core unavailable"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> reindexService.reindexWorkspaceScope(ws, actorId, 3L))
                .isInstanceOf(IllegalStateException.class);

        verify(ragIndexService, never()).indexIssueContext(any(), any(), any(), any(), any());
        verify(ragIndexService, never()).indexDocument(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
