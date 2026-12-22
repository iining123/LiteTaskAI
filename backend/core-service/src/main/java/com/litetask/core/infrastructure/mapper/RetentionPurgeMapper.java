package com.litetask.core.infrastructure.mapper;

import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.issue.IssueLabelEntity;
import com.litetask.core.domain.issue.IssueStateEntity;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Mapper for the physical-purge of expired aggregates (plan §8, task card C + extension).
 *
 * <p>Greenfield {@code FOR UPDATE SKIP LOCKED} claim protocol: the candidate claim and the aggregate
 * delete are invoked from {@link com.litetask.core.application.retention.RetentionPurgeBatchService}
 * inside ONE {@code @Transactional} method per batch, so the row lock is held for the whole delete
 * (releasing it between a claim transaction and a separate delete transaction would let another
 * instance re-claim the same row).
 *
 * <p>Each level only claims independently-expired resources whose parents are STILL ACTIVE (plan
 * §8.2): a Comment/Issue/State/Label under a soft-deleted parent is left for that parent's aggregate
 * purge to clean up, never claimed here. Workspace (top-level) has no parent. This avoids
 * double-processing the same row at two levels.
 */
@Mapper
public interface RetentionPurgeMapper {

    // ============================ Issue (existing, task card C) ============================

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) up to {@code limit} expired Issue rows whose
     * parent project and workspace are still active, oldest-expiry first. Claimed rows are then
     * deleted by the caller inside the same transaction.
     *
     * @param now   the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @param limit maximum number of rows to claim in one batch
     * @return the claimed issue rows
     */
    @Select("SELECT * FROM issues "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "AND EXISTS (SELECT 1 FROM projects p WHERE p.id = issues.project_id AND p.deleted_at IS NULL) "
            + "AND EXISTS (SELECT 1 FROM workspaces w WHERE w.id = issues.workspace_id AND w.deleted_at IS NULL) "
            + "ORDER BY purge_after, id "
            + "LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<IssueEntity> selectExpiredIssuesForPurge(@Param("now") Instant now, @Param("limit") int limit);

    @Delete("DELETE FROM comment_mentions WHERE issue_id = #{issueId}")
    int deleteCommentMentionsByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM comment_reactions WHERE comment_id IN "
            + "(SELECT id FROM issue_comments WHERE issue_id = #{issueId})")
    int deleteCommentReactionsByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issue_comments WHERE issue_id = #{issueId}")
    int deleteIssueCommentsByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issue_assignees WHERE issue_id = #{issueId}")
    int deleteIssueAssigneesByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issue_label_relations WHERE issue_id = #{issueId}")
    int deleteIssueLabelRelationsByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issue_subscribers WHERE issue_id = #{issueId}")
    int deleteIssueSubscribersByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issue_activities WHERE issue_id = #{issueId}")
    int deleteIssueActivitiesByIssue(@Param("issueId") UUID issueId);

    @Delete("DELETE FROM issues WHERE id = #{issueId}")
    int deleteIssueById(@Param("issueId") UUID issueId);

    // ============================ Comment (extension) ============================
    // Parent issue/project/workspace must be active; a comment under a deleted issue is left for the
    // Issue aggregate purge (or its parent's purge) to clean up.

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) up to {@code limit} expired IssueComment rows
     * whose parent issue / project / workspace are still active, oldest-expiry first. Comments
     * under a deleted parent are left for that parent's aggregate purge.
     *
     * @param now   the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @param limit maximum number of rows to claim in one batch
     * @return the claimed comment rows
     */
    @Select("SELECT * FROM issue_comments "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "AND EXISTS (SELECT 1 FROM issues i WHERE i.id = issue_comments.issue_id AND i.deleted_at IS NULL) "
            + "AND EXISTS (SELECT 1 FROM projects p WHERE p.id = issue_comments.project_id AND p.deleted_at IS NULL) "
            + "AND EXISTS (SELECT 1 FROM workspaces w WHERE w.id = issue_comments.workspace_id AND w.deleted_at IS NULL) "
            + "ORDER BY purge_after, id "
            + "LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<IssueCommentEntity> selectExpiredCommentsForPurge(@Param("now") Instant now, @Param("limit") int limit);

    @Delete("DELETE FROM comment_mentions WHERE comment_id = #{commentId}")
    int deleteCommentMentionsByComment(@Param("commentId") UUID commentId);

    @Delete("DELETE FROM comment_reactions WHERE comment_id = #{commentId}")
    int deleteCommentReactionsByComment(@Param("commentId") UUID commentId);

    @Delete("DELETE FROM issue_comments WHERE id = #{commentId}")
    int deleteIssueCommentById(@Param("commentId") UUID commentId);

    // ============================ Issue State (extension) ============================

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) up to {@code limit} expired IssueState rows
     * whose parent project (and its workspace) is still active, oldest-expiry first.
     *
     * @param now   the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @param limit maximum number of rows to claim in one batch
     * @return the claimed state rows
     */
    @Select("SELECT * FROM issue_states "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "AND EXISTS (SELECT 1 FROM projects p JOIN workspaces w ON w.id = p.workspace_id "
            + "           WHERE p.id = issue_states.project_id AND p.deleted_at IS NULL AND w.deleted_at IS NULL) "
            + "ORDER BY purge_after, id "
            + "LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<IssueStateEntity> selectExpiredStatesForPurge(@Param("now") Instant now, @Param("limit") int limit);

    @Delete("DELETE FROM issue_states WHERE id = #{stateId}")
    int deleteIssueStateById(@Param("stateId") UUID stateId);

    // ============================ Issue Label (extension) ============================
    // issue_label_relations are retained across the label's soft-delete window and physically removed
    // here, by label, when the label is purged (plan §5.6).

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) up to {@code limit} expired IssueLabel rows
     * whose parent project (and its workspace) is still active, oldest-expiry first.
     *
     * @param now   the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @param limit maximum number of rows to claim in one batch
     * @return the claimed label rows
     */
    @Select("SELECT * FROM issue_labels "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "AND EXISTS (SELECT 1 FROM projects p JOIN workspaces w ON w.id = p.workspace_id "
            + "           WHERE p.id = issue_labels.project_id AND p.deleted_at IS NULL AND w.deleted_at IS NULL) "
            + "ORDER BY purge_after, id "
            + "LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<IssueLabelEntity> selectExpiredLabelsForPurge(@Param("now") Instant now, @Param("limit") int limit);

    @Delete("DELETE FROM issue_label_relations WHERE label_id = #{labelId}")
    int deleteIssueLabelRelationsByLabel(@Param("labelId") UUID labelId);

    @Delete("DELETE FROM issue_labels WHERE id = #{labelId}")
    int deleteIssueLabelById(@Param("labelId") UUID labelId);

    // ============================ Project aggregate (extension) ============================
    // Claim one expired Project whose parent Workspace is still active. A project under a deleted
    // workspace is left for the Workspace aggregate purge. Deletes the full project tree.

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) one expired Project row whose parent workspace
     * is still active, oldest-expiry first. A project under a deleted workspace is left for the
     * Workspace aggregate purge.
     *
     * @param now the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @return the claimed project row, or {@code null} when none is eligible
     */
    @Select("SELECT * FROM projects "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "AND EXISTS (SELECT 1 FROM workspaces w WHERE w.id = projects.workspace_id AND w.deleted_at IS NULL) "
            + "ORDER BY purge_after, id "
            + "LIMIT 1 FOR UPDATE SKIP LOCKED")
    ProjectEntity selectExpiredProjectForPurge(@Param("now") Instant now);

    @Delete("DELETE FROM comment_mentions WHERE issue_id IN (SELECT id FROM issues WHERE project_id = #{projectId})")
    int deleteCommentMentionsByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM comment_reactions WHERE comment_id IN (SELECT id FROM issue_comments WHERE project_id = #{projectId})")
    int deleteCommentReactionsByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_comments WHERE project_id = #{projectId}")
    int deleteIssueCommentsByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_assignees WHERE issue_id IN (SELECT id FROM issues WHERE project_id = #{projectId})")
    int deleteIssueAssigneesByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_subscribers WHERE issue_id IN (SELECT id FROM issues WHERE project_id = #{projectId})")
    int deleteIssueSubscribersByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_activities WHERE issue_id IN (SELECT id FROM issues WHERE project_id = #{projectId})")
    int deleteIssueActivitiesByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issues WHERE project_id = #{projectId}")
    int deleteIssuesByProject(@Param("projectId") UUID projectId);

    /** Relations on this project's labels (kept across the label soft-delete window); removed by label. */
    @Delete("DELETE FROM issue_label_relations WHERE label_id IN (SELECT id FROM issue_labels WHERE project_id = #{projectId})")
    int deleteIssueLabelRelationsByProjectLabels(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_labels WHERE project_id = #{projectId}")
    int deleteIssueLabelsByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM issue_states WHERE project_id = #{projectId}")
    int deleteIssueStatesByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM project_members WHERE project_id = #{projectId}")
    int deleteProjectMembersByProject(@Param("projectId") UUID projectId);

    @Delete("DELETE FROM projects WHERE id = #{projectId}")
    int deleteProjectById(@Param("projectId") UUID projectId);

    // ============================ Workspace aggregate (extension) ============================
    // Top-level: no parent-active check. Deletes the full workspace tree (all descendant projects'
    // issues/comments/states/labels/members, then projects, then workspace_members, then the workspace).

    /**
     * Claims (with {@code FOR UPDATE SKIP LOCKED}) one expired Workspace row, oldest-expiry
     * first. Top-level aggregate: no parent-active check.
     *
     * @param now the purge boundary; only rows with {@code purge_after <= now} are claimed
     * @return the claimed workspace row, or {@code null} when none is eligible
     */
    @Select("SELECT * FROM workspaces "
            + "WHERE deleted_at IS NOT NULL AND purge_after <= #{now} "
            + "ORDER BY purge_after, id "
            + "LIMIT 1 FOR UPDATE SKIP LOCKED")
    WorkspaceEntity selectExpiredWorkspaceForPurge(@Param("now") Instant now);

    @Delete("DELETE FROM comment_mentions WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = #{workspaceId})")
    int deleteCommentMentionsByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM comment_reactions WHERE comment_id IN (SELECT id FROM issue_comments WHERE workspace_id = #{workspaceId})")
    int deleteCommentReactionsByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_comments WHERE workspace_id = #{workspaceId}")
    int deleteIssueCommentsByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_assignees WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = #{workspaceId})")
    int deleteIssueAssigneesByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_subscribers WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = #{workspaceId})")
    int deleteIssueSubscribersByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_activities WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = #{workspaceId})")
    int deleteIssueActivitiesByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issues WHERE workspace_id = #{workspaceId}")
    int deleteIssuesByWorkspace(@Param("workspaceId") UUID workspaceId);

    /** Relations on this workspace's labels (across all its projects); removed by label. */
    @Delete("DELETE FROM issue_label_relations WHERE label_id IN "
            + "(SELECT id FROM issue_labels WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = #{workspaceId}))")
    int deleteIssueLabelRelationsByWorkspaceLabels(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_labels WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = #{workspaceId})")
    int deleteIssueLabelsByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM issue_states WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = #{workspaceId})")
    int deleteIssueStatesByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM project_members WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = #{workspaceId})")
    int deleteProjectMembersByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM projects WHERE workspace_id = #{workspaceId}")
    int deleteProjectsByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM workspace_members WHERE workspace_id = #{workspaceId}")
    int deleteWorkspaceMembersByWorkspace(@Param("workspaceId") UUID workspaceId);

    @Delete("DELETE FROM workspaces WHERE id = #{workspaceId}")
    int deleteWorkspaceById(@Param("workspaceId") UUID workspaceId);

    // --- backlog / dry-run counts (plan §16.2) ---
    // Read-only counts of expired-but-not-yet-purged rows per resource type (deleted_at IS NOT NULL
    // AND purge_after <= now). Purged rows are physically gone, so this is exactly the backlog the
    // next purge run would claim. Used by the backlog report endpoint - NOT a "run purge" API.

    @Select("SELECT count(*) FROM workspaces WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredWorkspaces(@Param("now") Instant now);

    @Select("SELECT count(*) FROM projects WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredProjects(@Param("now") Instant now);

    @Select("SELECT count(*) FROM issues WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredIssues(@Param("now") Instant now);

    @Select("SELECT count(*) FROM issue_comments WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredComments(@Param("now") Instant now);

    @Select("SELECT count(*) FROM issue_states WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredStates(@Param("now") Instant now);

    @Select("SELECT count(*) FROM issue_labels WHERE deleted_at IS NOT NULL AND purge_after <= #{now}")
    long countExpiredLabels(@Param("now") Instant now);
}
