package com.litetask.core.application.rag;

import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.dto.request.RagSourceVisibilityRequest;
import com.litetask.core.infrastructure.mapper.IssueCommentMapper;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Batch visibility check for RAG source filtering (plan §10.4). Returns the subset of ISSUE/COMMENT
 * source ids that are still visible (active), so ai-service can drop deleted-content vectors that
 * linger while a {@code rag.*.delete} MQ event is in flight.
 *
 * <p>The parent project/workspace are NOT re-checked: the RAG search is already scoped to an active
 * {@code (workspaceId, projectId)} (an /ask against a deleted project fails earlier at
 * {@code getProjectContext}), so only the source row itself can have gone soft-deleted. For a
 * COMMENT, the parent ISSUE is also checked - an issue can be soft-deleted independently while the
 * project stays active, and a comment under a deleted issue must not surface.
 *
 * <p>{@code selectBatchIds} respects {@code @TableLogic}, so it returns only active rows - the
 * visibility set is exactly the active subset (plus the comment parent-issue check).
 */
@Service
@RequiredArgsConstructor
public class RagVisibilityService {

    private final IssueMapper issueMapper;
    private final IssueCommentMapper issueCommentMapper;

    /**
     * Filters the given ISSUE/COMMENT source refs to the subset still visible for RAG: an ISSUE is
     * visible iff its row is active; a COMMENT is visible iff its row is active AND its parent issue
     * is still active (an issue can be soft-deleted independently while the project stays active).
     * The parent project/workspace are not re-checked - the RAG search is already scoped to an active
     * project (see class docs). Null/duplicate/unknown source refs are ignored.
     *
     * @param sources the source refs to check; may be {@code null} (returns an empty set)
     * @return the set of source ids that are still visible
     */
    public Set<UUID> checkVisibility(List<RagSourceVisibilityRequest.SourceRef> sources) {
        Set<UUID> visible = new HashSet<>();
        if (sources == null || sources.isEmpty()) {
            return visible;
        }

        List<UUID> issueIds = sources.stream()
                .filter(s -> "ISSUE".equals(s.sourceType()))
                .map(RagSourceVisibilityRequest.SourceRef::sourceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
        List<UUID> commentIds = sources.stream()
                .filter(s -> "COMMENT".equals(s.sourceType()))
                .map(RagSourceVisibilityRequest.SourceRef::sourceId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();

        // ISSUE: active (parent project is the active RAG search scope).
        if (!issueIds.isEmpty()) {
            for (IssueEntity issue : issueMapper.selectByIds(issueIds)) {
                visible.add(issue.getId());
            }
        }

        // COMMENT: active AND parent issue active (an issue can be soft-deleted independently).
        if (!commentIds.isEmpty()) {
            for (IssueCommentEntity comment : issueCommentMapper.selectByIds(commentIds)) {
                if (issueMapper.selectById(comment.getIssueId()) != null) {
                    visible.add(comment.getId());
                }
            }
        }

        return visible;
    }
}
