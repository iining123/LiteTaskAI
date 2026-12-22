package com.litetask.ai.rag;

import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.dto.RagReindexJobResponse;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * RAG reindex orchestration, shared by the HTTP manual entry and the MQ lifecycle (restore) entry
 * (task card F #8, #9).
 *
 * <p>The core orchestration {@link #reindexProjectCore} takes the {@code actorId} EXPLICITLY (it does
 * NOT read {@link UserContextHolder} - common-mq only restores MDC, it does not build a
 * UserContextHolder, so an MQ-driven reindex has none). The HTTP entry resolves the actor from the
 * request's {@link UserContextHolder} and delegates; the MQ lifecycle handler passes the lifecycle
 * event's {@code actorId}. There is no system-actor model, so a null actor is propagated as-is
 * (core-service fail-closes) - we never fabricate a fixed UUID (plan §1.5 / §10.3).
 *
 * <p>Issue/Comment ids come from core-service; Document storage context comes from infra-service. A
 * failure to list either is fail-closed (empty list) - the reindex proceeds for whatever it could
 * resolve rather than erroring the whole request.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagReindexService {

    private static final String NOTE = "M12 reindexes Issues, Comments and Project Documents.";

    private final AiPermissionService permissionService;
    private final AiCoreClient aiCoreClient;
    private final AiInfraClient aiInfraClient;
    private final RagIndexService ragIndexService;

    /**
     * HTTP manual entry: permission-checks against the request user, then delegates to the core
     * orchestration with that user as the actor.
     */
    public RagReindexJobResponse reindex(UUID projectId) {
        permissionService.requireProjectAccess(projectId);
        UUID userId = currentUserId();
        return reindexProjectCore(projectId, userId);
    }

    /**
     * Core project-reindex orchestration (task card F #8). Rebuilds every Issue, Comment AND Project
     * Document vector in the project. Each entity is dispatched onto the RAG executor via
     * {@link RagIndexService}; the method waits for each to finish so the {@code reindexed}/
     * {@code failed} counts reflect the real outcome, and returns a summary while the job lifecycle
     * is tracked in {@code rag_index_jobs}.
     *
     * <p>Runs under the explicit {@code actorId} (set into MDC so the index methods' actorUserId()
     * picks it up and persists it into the job retry context - task card F #9). Used by both the HTTP
     * entry and the {@code project.restored} MQ lifecycle handler - there is deliberately NO second
     * Project-reindex implementation.
     */
    public RagReindexJobResponse reindexProjectCore(UUID projectId, UUID actorId) {
        return reindexProjectCore(projectId, actorId, 0L);
    }

    /**
     * Core project-reindex orchestration with an optional lifecycle version (plan §10.3, blocking
     * issue #2). {@code lifecycleVersion > 0} for the {@code project.restored} path (carries a PROJECT
     * guard so a stale reindex skips if a newer event superseded); 0 for the HTTP manual path.
     *
     * <p>Runs under the explicit {@code actorId} (set into MDC so the index methods' actorUserId()
     * picks it up and persists it into the job retry context - task card F #9). Used by both the HTTP
     * entry and the {@code project.restored} MQ lifecycle handler - there is deliberately NO second
     * Project-reindex implementation.
     */
    public RagReindexJobResponse reindexProjectCore(UUID projectId, UUID actorId, long lifecycleVersion) {
        UUID eventId = UUID.randomUUID();
        try (var ignored = mdcUserId(actorId)) {
            AiCoreClient.ProjectContext project = aiCoreClient.getProjectContext(projectId, actorId);
            if (project == null || project.workspaceId() == null) {
                log.warn("reindex could not resolve project context projectId={}", projectId);
                return new RagReindexJobResponse(projectId, 0, 0, 0, NOTE);
            }
            UUID workspaceId = project.workspaceId();
            LifecycleGuard guard = lifecycleVersion > 0
                    ? new LifecycleGuard(RagLifecycleStateService.RESOURCE_PROJECT, projectId, lifecycleVersion) : null;

            List<UUID> issueIds = aiCoreClient.listProjectIssueIds(projectId, actorId);
            List<AiCoreClient.CommentRef> commentRefs = aiCoreClient.listProjectCommentRefs(projectId, actorId);
            List<AiInfraClient.DocumentRagContext> documents = aiInfraClient.listProjectDocumentContext(projectId, actorId);

            int reindexed = dispatchIssues(eventId, workspaceId, projectId, issueIds, guard);
            reindexed += dispatchComments(eventId, workspaceId, projectId, commentRefs, guard);
            reindexed += dispatchDocuments(eventId, workspaceId, projectId, documents, guard);

            int total = issueIds.size() + commentRefs.size() + documents.size();
            int failed = total - reindexed;
            log.info("rag reindex submitted projectId={} total={} reindexed={} failed={} traceId={}",
                    projectId, total, reindexed, failed, MDC.get("traceId"));
            return new RagReindexJobResponse(projectId, total, reindexed, total - reindexed, NOTE);
        }
    }

    /**
     * Issue-scope reindex on {@code issue.restored} (plan §10.3): rebuild the Issue AND its Comments
     * (their vectors were dropped on the issue's delete). Comments are resolved by listing the
     * project's comment refs and filtering by {@code issueId} - ai-service has no per-issue comment
     * listing endpoint, so this reuses {@link AiCoreClient#listProjectCommentRefs}.
     */
    public int reindexIssueScope(UUID issueId, UUID projectId, UUID workspaceId, UUID actorId,
                                 long lifecycleVersion) {
        UUID eventId = UUID.randomUUID();
        try (var ignored = mdcUserId(actorId)) {
            LifecycleGuard guard = lifecycleVersion > 0
                    ? new LifecycleGuard(RagLifecycleStateService.RESOURCE_ISSUE, issueId, lifecycleVersion) : null;
            int reindexed = 0;
            try {
                ragIndexService.indexIssue(eventId, workspaceId, projectId, issueId, guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("issue-scope reindex failed for issue {} in project {}: {}", issueId, projectId, ex.toString());
            }
            List<AiCoreClient.CommentRef> refs = aiCoreClient.listProjectCommentRefs(projectId, actorId);
            for (AiCoreClient.CommentRef ref : refs) {
                if (issueId.equals(ref.issueId())) {
                    try {
                        ragIndexService.indexComment(eventId, workspaceId, projectId, ref.commentId(), ref.issueId(), guard).join();
                        reindexed++;
                    } catch (Exception ex) {
                        log.warn("issue-scope reindex failed for comment {} in issue {}: {}",
                                ref.commentId(), issueId, ex.toString());
                    }
                }
            }
            log.info("rag issue-scope reindex issueId={} projectId={} reindexed={}", issueId, projectId, reindexed);
            return reindexed;
        }
    }

    /**
     * Workspace-scope reindex on {@code workspace.restored} (plan §10.3, blocking issue #3): fetch the
     * workspace's full reindex context (active projects + their issue ids + comment refs) AND its
     * document storage context in TWO bulk calls, both authorized once as the workspace OWNER/ADMIN
     * (the restorer) via the internal core/infra endpoints. This bypasses the per-project
     * {@code requireProjectMember} wall that {@code reindexProjectCore} hits - a workspace owner is
     * not necessarily a member of every project, so the per-project path silently returned 0 and left
     * vectors unrebuilt. The actorId is the user who restored the workspace (propagated from the
     * lifecycle event - never a fabricated system UUID, plan §1.5 / §10.3). Each project's
     * issues/comments/documents are dispatched onto the RAG executor via {@link RagIndexService},
     * reusing the same dispatch helpers as the HTTP reindex path (no second implementation).
     */
    public int reindexWorkspaceScope(UUID workspaceId, UUID actorId, long lifecycleVersion) {
        try (var ignored = mdcUserId(actorId)) {
            LifecycleGuard guard = lifecycleVersion > 0
                    ? new LifecycleGuard(RagLifecycleStateService.RESOURCE_WORKSPACE, workspaceId, lifecycleVersion) : null;
            AiCoreClient.WorkspaceReindexContext ctx =
                    aiCoreClient.getWorkspaceReindexContext(workspaceId, actorId);
            if (ctx == null) {
                throw new IllegalStateException("core-service returned no workspace reindex context");
            }
            if (ctx.projects() == null || ctx.projects().isEmpty()) {
                log.info("rag workspace-scope reindex found no projects workspaceId={} actorId={}", workspaceId, actorId);
                return 0;
            }
            // Bulk document context (authorized as workspace OWNER/ADMIN), grouped by project. A null
            // result (infra failure) fails-closed to an empty list - documents are skipped, not fatal.
            List<AiInfraClient.WorkspaceDocumentRagContext> docs =
                    aiInfraClient.listWorkspaceDocumentContext(workspaceId, actorId);
            Map<UUID, List<AiInfraClient.WorkspaceDocumentRagContext>> docsByProject = docs.stream()
                    .filter(d -> d.projectId() != null)
                    .collect(java.util.stream.Collectors.groupingBy(
                            AiInfraClient.WorkspaceDocumentRagContext::projectId));

            UUID eventId = UUID.randomUUID();
            int reindexed = 0;
            for (AiCoreClient.ProjectReindexContext project : ctx.projects()) {
                UUID projectId = project.projectId();
                UUID workspaceIdResolved = project.workspaceId() != null ? project.workspaceId() : workspaceId;
                try {
                    // Index directly from the bulk-fetched FULL contexts (no per-issue/comment detail
                    // fetch), so a workspace owner who is not a member of every project still rebuilds
                    // every issue/comment vector (blocking issue #3).
                    reindexed += dispatchIssueContexts(eventId, workspaceIdResolved, projectId, project.issues(), guard);
                    reindexed += dispatchCommentContexts(eventId, workspaceIdResolved, projectId, project.comments(), guard);
                    // Reuse dispatchDocuments by mapping the workspace doc context to the per-project shape.
                    List<AiInfraClient.DocumentRagContext> projectDocs =
                            docsByProject.getOrDefault(projectId, List.of()).stream()
                                    .map(d -> new AiInfraClient.DocumentRagContext(
                                            d.documentId(), d.bucket(), d.objectKey(),
                                            d.filename(), d.contentType()))
                                    .toList();
                    reindexed += dispatchDocuments(eventId, workspaceIdResolved, projectId, projectDocs, guard);
                } catch (Exception ex) {
                    log.warn("workspace-scope reindex failed for project {} in workspace {}: {}",
                            projectId, workspaceId, ex.toString());
                }
            }
            log.info("rag workspace-scope reindex workspaceId={} projectCount={} reindexed={}",
                    workspaceId, ctx.projects().size(), reindexed);
            return reindexed;
        }
    }

    private int dispatchIssues(UUID eventId, UUID workspaceId, UUID projectId, List<UUID> issueIds,
                                LifecycleGuard guard) {
        int reindexed = 0;
        for (UUID issueId : issueIds) {
            try {
                ragIndexService.indexIssue(eventId, workspaceId, projectId, issueId, guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("reindex dispatch failed for issue {} in project {}: {}",
                        issueId, projectId, ex.toString());
            }
        }
        return reindexed;
    }

    private int dispatchComments(UUID eventId, UUID workspaceId, UUID projectId,
                                 List<AiCoreClient.CommentRef> commentRefs, LifecycleGuard guard) {
        int reindexed = 0;
        for (AiCoreClient.CommentRef ref : commentRefs) {
            try {
                ragIndexService.indexComment(eventId, workspaceId, projectId, ref.commentId(), ref.issueId(), guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("reindex dispatch failed for comment {} in project {}: {}",
                        ref.commentId(), projectId, ex.toString());
            }
        }
        return reindexed;
    }

    /**
     * Workspace-scope reindex dispatch (blocking issue #3): index issues from their pre-fetched full
     * {@link AiCoreClient.IssueRagContext} (no per-issue detail fetch), so a workspace owner who is
     * not a member of every project still rebuilds every issue vector.
     */
    private int dispatchIssueContexts(UUID eventId, UUID workspaceId, UUID projectId,
                                      List<AiCoreClient.IssueRagContext> issues, LifecycleGuard guard) {
        int reindexed = 0;
        for (AiCoreClient.IssueRagContext issue : issues) {
            try {
                ragIndexService.indexIssueContext(eventId, workspaceId, projectId, issue, guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("reindex dispatch failed for issue {} in project {}: {}",
                        issue.issueId(), projectId, ex.toString());
            }
        }
        return reindexed;
    }

    /** Workspace-scope reindex dispatch for comments - see {@link #dispatchIssueContexts}. */
    private int dispatchCommentContexts(UUID eventId, UUID workspaceId, UUID projectId,
                                        List<AiCoreClient.CommentRagContext> comments, LifecycleGuard guard) {
        int reindexed = 0;
        for (AiCoreClient.CommentRagContext comment : comments) {
            try {
                ragIndexService.indexCommentContext(eventId, workspaceId, projectId, comment, guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("reindex dispatch failed for comment {} in project {}: {}",
                        comment.commentId(), projectId, ex.toString());
            }
        }
        return reindexed;
    }

    private int dispatchDocuments(UUID eventId, UUID workspaceId, UUID projectId,
                                  List<AiInfraClient.DocumentRagContext> documents, LifecycleGuard guard) {
        int reindexed = 0;
        for (AiInfraClient.DocumentRagContext doc : documents) {
            try {
                ragIndexService.indexDocument(eventId, workspaceId, projectId, doc.documentId(),
                        doc.bucket(), doc.objectKey(), doc.filename(), doc.contentType(), guard).join();
                reindexed++;
            } catch (Exception ex) {
                log.warn("reindex dispatch failed for document {} in project {}: {}",
                        doc.documentId(), projectId, ex.toString());
            }
        }
        return reindexed;
    }

    private static UUID currentUserId() {
        CurrentUser u = UserContextHolder.get();
        return u == null ? null : u.getUserId();
    }

    /**
     * Sets the explicit {@code actorId} into MDC so {@link RagIndexService#actorUserId()} picks it up
     * and persists it into the rag_index_jobs retry context. Null actor -> no MDC userId (core
     * fail-closes); we never substitute a fake UUID.
     */
    private static MDC.MDCCloseable mdcUserId(UUID actorId) {
        if (actorId == null) {
            return null;
        }
        return MDC.putCloseable("userId", actorId.toString());
    }
}
