package com.litetask.ai.infrastructure.client;

import java.util.UUID;

/**
 * Cross-service client that ai-service uses to talk to core-service.
 * <p>
 * ai-service must NEVER write to core business tables. It only:
 * <ul>
 *   <li>verifies project / issue access for the calling user</li>
 *   <li>reads issue context for summarize / breakdown / weekly-report</li>
 * </ul>
 * The implementation is swappable (RestClient in prod, mock in tests / local dev).
 */
public interface AiCoreClient {

    /** Returns {@code true} when {@code userId} can access {@code projectId}. */
    boolean canAccessProject(UUID projectId, UUID userId);

    /** Returns {@code true} when {@code userId} can access {@code issueId}. */
    boolean canAccessIssue(UUID issueId, UUID userId);

    /**
     * Fetch a minimal issue context for AI operations. Returns {@code null} when the issue
     * is missing OR the caller has no access (the implementation must fail-closed).
     */
    IssueContext getIssueContext(UUID issueId, UUID userId);

    /**
     * Fetch the richer issue context needed to build a RAG Document: identifier, number,
     * title, description, state, priority, assignee display names and label names.
     * Returns {@code null} when the issue is missing OR the caller has no access.
     */
    IssueRagContext getIssueRagContext(UUID issueId, UUID userId);

    /**
     * Fetch the comment + parent-issue context needed to build a RAG Document. Returns
     * {@code null} when the comment (or its issue) is missing OR the caller has no access.
     */
    CommentRagContext getCommentRagContext(UUID commentId, UUID issueId, UUID userId);

    /**
     * Fetch a minimal project context. Returns {@code null} when the project is missing OR
     * the caller has no access. Used by RAG {@code /ask} to resolve the workspaceId that
     * scopes the vector search.
     */
    ProjectContext getProjectContext(UUID projectId, UUID userId);

    /**
     * List the issue ids belonging to {@code projectId} (newest first). Used by the RAG
     * reindex endpoint. Returns an empty list on any failure (fail-closed).
     */
    java.util.List<UUID> listProjectIssueIds(UUID projectId, UUID userId);

    /**
     * List the {@code (commentId, issueId)} pairs for every comment in a project (via each
     * issue's comment listing). Used by the RAG reindex endpoint to rebuild the Comment index.
     * Returns an empty list on any failure (fail-closed).
     */
    java.util.List<CommentRef> listProjectCommentRefs(UUID projectId, UUID userId);

    /**
     * List the project ids belonging to {@code workspaceId} (active projects only - core's list
     * endpoint filters soft-deleted). Used by the RAG workspace-scope reindex on
     * {@code workspace.restored} (plan §10.3) to enumerate the projects to reindex. Returns an empty
     * list on any failure (fail-closed).
     */
    java.util.List<UUID> listWorkspaceProjectIds(UUID workspaceId, UUID userId);

    /**
     * Fetch the workspace-scope RAG reindex context in one batch: every active project with its
     * active issue ids and comment refs (plan §10.3, blocking issue #3). Used by the
     * {@code workspace.restored} reindex to rebuild ALL projects' RAG authorized once as the
     * workspace OWNER/ADMIN (the restorer), bypassing the per-project membership wall that
     * {@code getProjectContext}/{@code listProjectIssueIds} enforce. Returns {@code null} on any
     * failure (fail-closed - the caller reindexes nothing rather than erroring).
     */
    /**
     * Returns the complete workspace restore context. Transport, HTTP and malformed-response
     * failures are surfaced as exceptions so lifecycle consumption/retry cannot mistake them for an
     * empty workspace and permanently acknowledge a partial restore.
     */
    WorkspaceReindexContext getWorkspaceReindexContext(UUID workspaceId, UUID userId);

    /**
     * Batch-check which of the given ISSUE/COMMENT sources are still visible (active) in core
     * (plan §10.4). Returns the set of visible source ids; ai-service drops any vector candidate
     * whose sourceId is NOT in the set. Fail-closed: returns an empty set on any error (all
     * candidates dropped - no deleted content leaks, but RAG returns nothing while core is down).
     */
    java.util.Set<UUID> checkSourceVisibility(java.util.List<SourceRef> sources, UUID userId);

    /** One RAG candidate for the visibility check: {@code ISSUE} or {@code COMMENT} plus its id. */
    record SourceRef(String sourceType, UUID sourceId) {
    }

    /** A comment id plus its parent issue id, returned by {@link #listProjectCommentRefs}. */
    record CommentRef(UUID commentId, UUID issueId) {
    }

    /**
     * Lightweight context object. Kept narrow to discourage AI service from leaking
     * unrelated core fields into prompts / logs.
     */
    record IssueContext(
            UUID issueId,
            UUID projectId,
            UUID workspaceId,
            String title,
            String description,
            String stateName,
            String priority
    ) {
    }

    /**
     * Richer issue context used to assemble the structured RAG Document text.
     */
    record IssueRagContext(
            UUID issueId,
            UUID workspaceId,
            UUID projectId,
            String identifier,
            Integer number,
            String issueKey,
            String title,
            String description,
            String stateName,
            String priority,
            java.util.List<String> assigneeNames,
            java.util.List<String> labelNames
    ) {
    }

    /**
     * Comment context (with parent issue scope) used to assemble the structured RAG Document text.
     */
    record CommentRagContext(
            UUID commentId,
            UUID issueId,
            UUID workspaceId,
            UUID projectId,
            String issueKey,
            String issueTitle,
            String authorName,
            String content,
            java.time.LocalDateTime createdAt
    ) {
    }

    /**
     * Minimal project context for RAG scope resolution.
     */
    record ProjectContext(
            UUID projectId,
            UUID workspaceId,
            String identifier
    ) {
    }

    /**
     * Workspace-scope reindex context (plan §10.3, blocking issue #3): every active project with its
     * active issues' and comments' FULL RAG context, fetched in one batch authorized as the workspace
     * OWNER/ADMIN. Carrying the full content (not just ids) lets {@code reindexWorkspaceScope} index
     * directly via {@code indexIssueContext}/{@code indexCommentContext} WITHOUT calling the
     * membership-gated per-issue detail endpoint (which 403s for a workspace owner who is not a
     * member of every project).
     */
    record WorkspaceReindexContext(java.util.List<ProjectReindexContext> projects) {
    }

    /** One project's reindex context within a {@link WorkspaceReindexContext}. */
    record ProjectReindexContext(
            UUID projectId,
            UUID workspaceId,
            String identifier,
            java.util.List<IssueRagContext> issues,
            java.util.List<CommentRagContext> comments
    ) {
    }
}
