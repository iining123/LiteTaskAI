package com.litetask.core.dto.response;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Workspace-scope RAG reindex context (plan §10.3, blocking issue #3). Returned by the internal
 * {@code /internal/api/v1/rag/workspaces/{workspaceId}/reindex-context} endpoint so ai-service can
 * rebuild every project's RAG on {@code workspace.restored} WITHOUT per-project membership: the
 * caller is authorized once as the workspace OWNER/ADMIN (the user who restored the workspace), and
 * this response carries the active projects plus the FULL Issue and Comment RAG context (content,
 * not just ids) in one batch.
 *
 * <p>Carrying the full content lets ai-service index directly via {@code indexIssueContext} /
 * {@code indexCommentContext}, skipping the membership-gated per-issue detail endpoint that would
 * 403 for a workspace owner who is not a member of every project (blocking issue #3, residual fix).
 *
 * <p>Only ACTIVE projects/issues/comments are included ({@code @TableLogic} filters soft-deleted
 * rows) - a project that was soft-deleted independently is excluded (its RAG was already
 * scope-deleted on its own delete event), and a comment under a soft-deleted issue is excluded.
 */
public record WorkspaceReindexContextResponse(
        /** Active projects to reindex, each carrying its own issue/comment contexts. */
        List<ProjectReindexContext> projects
) {

    /** One project's reindex context: its identity plus the active issues/comments to rebuild. */
    public record ProjectReindexContext(
            /** Project id. */
            UUID projectId,
            /** Workspace id. */
            UUID workspaceId,
            /** Project identifier. */
            String identifier,
            /** Active issues of the project to rebuild. */
            List<IssueRagContext> issues,
            /** Active comments of the project to rebuild. */
            List<CommentRagContext> comments
    ) {
    }

    /** Full Issue RAG context (mirrors ai-service's IssueRagContext - the content needed to index). */
    public record IssueRagContext(
            /** Issue id. */
            UUID issueId,
            /** Workspace id. */
            UUID workspaceId,
            /** Project id the issue belongs to. */
            UUID projectId,
            /** Parent project's identifier. */
            String identifier,
            /** Issue sequence number within the project. */
            Integer number,
            /** Issue key ({@code identifier-number}). */
            String issueKey,
            /** Issue title. */
            String title,
            /** Issue description. */
            String description,
            /** Name of the issue's current state. */
            String stateName,
            /** Issue priority. */
            String priority,
            /** Display names of the issue assignees. */
            List<String> assigneeNames,
            /** Names of the issue labels. */
            List<String> labelNames
    ) {
    }

    /** Full Comment RAG context (mirrors ai-service's CommentRagContext - the content needed to index). */
    public record CommentRagContext(
            /** Comment id. */
            UUID commentId,
            /** Issue id the comment belongs to. */
            UUID issueId,
            /** Workspace id. */
            UUID workspaceId,
            /** Project id. */
            UUID projectId,
            /** Issue key of the parent issue. */
            String issueKey,
            /** Title of the parent issue. */
            String issueTitle,
            /** Display name of the comment author. */
            String authorName,
            /** Comment body. */
            String content,
            /** When the comment was created. */
            LocalDateTime createdAt
    ) {
    }
}
