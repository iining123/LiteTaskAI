package com.litetask.core.application.retention;

import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.domain.comment.IssueCommentEntity;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.issue.IssueLabelEntity;
import com.litetask.core.domain.issue.IssueStateEntity;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.infrastructure.mapper.RetentionPurgeMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One purge batch = one transaction: claim a batch of expired aggregates with
 * {@code FOR UPDATE SKIP LOCKED}, delete each aggregate's full subtree in the explicit order and
 * write its {@code *.purged} outbox event - all in the SAME transaction (plan §8.2 / §8.3).
 *
 * <p>On any failure the transaction rolls back wholesale: there is deliberately NO try/catch inside
 * the loop that could swallow the error and commit a half-deleted aggregate. The caller
 * ({@link RetentionPurgeJob}) catches at the batch boundary, AFTER the rollback, so a failed batch
 * leaves the DB consistent and its rows keep their original {@code purge_after} for the next run.
 *
 * <p>Purge order per run (driven by the Job): Workspace -> Project -> Issue -> Comment -> State ->
 * Label. Each level only claims independently-expired resources whose parents are STILL ACTIVE, so a
 * resource under a soft-deleted parent is left for that parent's aggregate purge (no
 * double-processing). Workspace/Project claim ONE root per transaction (large subtrees); Issue/
 * Comment/State/Label claim a small batch per transaction.
 *
 * <p>{@code local_outbox_events} is never deleted here (plan §7.3): the just-written {@code *.purged}
 * events would be lost. The outbox has its own independent retention.
 *
 * <p>{@code actorId} is null on purged events - there is no system-actor model yet (plan §1.5); the
 * purge runs without a user context, and {@code deleted_by} is explicitly allowed to be null for
 * system deletes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetentionPurgeBatchService {

    private final RetentionPurgeMapper retentionPurgeMapper;
    private final OutboxEventPublisher outboxEventPublisher;

    // ============================ Workspace (one root per transaction) ============================

    /**
     * Claims one expired workspace (or none if nothing is eligible) and purges its whole subtree in a
     * single transaction - comments, issues, labels, states, project and workspace members, then the
     * workspace itself - emitting a {@code workspace.purged} outbox event.
     *
     * @param now the purge cutoff; only workspaces whose {@code purge_after} is at or before this are eligible
     * @return 1 if a workspace was purged, 0 if nothing was eligible
     */
    @Transactional
    public int purgeWorkspaceBatch(Instant now) {
        WorkspaceEntity ws = retentionPurgeMapper.selectExpiredWorkspaceForPurge(now);
        if (ws == null) {
            return 0;
        }
        purgeWorkspaceAggregate(ws);
        return 1;
    }

    private void purgeWorkspaceAggregate(WorkspaceEntity ws) {
        UUID workspaceId = ws.getId();
        // Issue subtree (comments/relations/activities/issues) scoped to the workspace.
        retentionPurgeMapper.deleteCommentMentionsByWorkspace(workspaceId);
        retentionPurgeMapper.deleteCommentReactionsByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssueCommentsByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssueAssigneesByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssueSubscribersByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssueActivitiesByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssuesByWorkspace(workspaceId);
        // issue_label_relations link this workspace's issues to its labels; removed by label (covers
        // all relations across the workspace's projects) before the labels themselves are deleted.
        retentionPurgeMapper.deleteIssueLabelRelationsByWorkspaceLabels(workspaceId);
        retentionPurgeMapper.deleteIssueLabelsByWorkspace(workspaceId);
        retentionPurgeMapper.deleteIssueStatesByWorkspace(workspaceId);
        retentionPurgeMapper.deleteProjectMembersByWorkspace(workspaceId);
        retentionPurgeMapper.deleteProjectsByWorkspace(workspaceId);
        retentionPurgeMapper.deleteWorkspaceMembersByWorkspace(workspaceId);
        retentionPurgeMapper.deleteWorkspaceById(workspaceId);

        outboxEventPublisher.publishEvent("workspace.purged",
                new ResourceLifecycleEventPayload("Workspace", ws.getId(), ws.getId(), null, null, null,
                        "PURGED", ws.getLifecycleVersion() + 1, ws.getDeletedAt(), ws.getPurgeAfter()));
    }

    // ============================ Project (one root per transaction) ============================

    /**
     * Claims one expired project (or none if nothing is eligible) whose parent workspace is still
     * active, and purges its subtree in a single transaction - comments, issues, labels, states and
     * project members, then the project itself - emitting a {@code project.purged} outbox event.
     *
     * @param now the purge cutoff; only projects whose {@code purge_after} is at or before this are eligible
     * @return 1 if a project was purged, 0 if nothing was eligible
     */
    @Transactional
    public int purgeProjectBatch(Instant now) {
        ProjectEntity proj = retentionPurgeMapper.selectExpiredProjectForPurge(now);
        if (proj == null) {
            return 0;
        }
        purgeProjectAggregate(proj);
        return 1;
    }

    private void purgeProjectAggregate(ProjectEntity proj) {
        UUID projectId = proj.getId();
        retentionPurgeMapper.deleteCommentMentionsByProject(projectId);
        retentionPurgeMapper.deleteCommentReactionsByProject(projectId);
        retentionPurgeMapper.deleteIssueCommentsByProject(projectId);
        retentionPurgeMapper.deleteIssueAssigneesByProject(projectId);
        retentionPurgeMapper.deleteIssueSubscribersByProject(projectId);
        retentionPurgeMapper.deleteIssueActivitiesByProject(projectId);
        retentionPurgeMapper.deleteIssuesByProject(projectId);
        // issue_label_relations link this project's issues to its labels; removed by label (covers all
        // relations in the project) before the labels themselves are deleted.
        retentionPurgeMapper.deleteIssueLabelRelationsByProjectLabels(projectId);
        retentionPurgeMapper.deleteIssueLabelsByProject(projectId);
        retentionPurgeMapper.deleteIssueStatesByProject(projectId);
        retentionPurgeMapper.deleteProjectMembersByProject(projectId);
        retentionPurgeMapper.deleteProjectById(projectId);

        outboxEventPublisher.publishEvent("project.purged",
                new ResourceLifecycleEventPayload("Project", proj.getId(), proj.getWorkspaceId(),
                        proj.getId(), proj.getWorkspaceId(), null,
                        "PURGED", proj.getLifecycleVersion() + 1, proj.getDeletedAt(), proj.getPurgeAfter()));
    }

    // ============================ Issue (batch per transaction) ============================

    /**
     * Claims up to {@code batchSize} expired issues (whose workspace and project are still active) and
     * purges each one's subtree in a single transaction - mentions, reactions, comments, assignees,
     * label relations, subscribers and activities, then the issue - each with an {@code issue.purged}
     * outbox event.
     *
     * @param now       the purge cutoff; only issues whose {@code purge_after} is at or before this are eligible
     * @param batchSize maximum number of issues claimed in this transaction
     * @return number of issues purged (0 when nothing was eligible)
     */
    @Transactional
    public int purgeIssueBatch(Instant now, int batchSize) {
        List<IssueEntity> claimed = retentionPurgeMapper.selectExpiredIssuesForPurge(now, batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        for (IssueEntity issue : claimed) {
            purgeIssueAggregate(issue);
        }
        return claimed.size();
    }

    private void purgeIssueAggregate(IssueEntity issue) {
        UUID issueId = issue.getId();
        retentionPurgeMapper.deleteCommentMentionsByIssue(issueId);
        retentionPurgeMapper.deleteCommentReactionsByIssue(issueId);
        retentionPurgeMapper.deleteIssueCommentsByIssue(issueId);
        retentionPurgeMapper.deleteIssueAssigneesByIssue(issueId);
        retentionPurgeMapper.deleteIssueLabelRelationsByIssue(issueId);
        retentionPurgeMapper.deleteIssueSubscribersByIssue(issueId);
        retentionPurgeMapper.deleteIssueActivitiesByIssue(issueId);
        retentionPurgeMapper.deleteIssueById(issueId);

        outboxEventPublisher.publishEvent("issue.purged",
                new ResourceLifecycleEventPayload("Issue", issue.getId(), issue.getWorkspaceId(),
                        issue.getProjectId(), issue.getProjectId(), null,
                        "PURGED", issue.getLifecycleVersion() + 1, issue.getDeletedAt(), issue.getPurgeAfter()));
    }

    // ============================ Comment (batch per transaction) ============================

    /**
     * Claims up to {@code batchSize} expired comments and purges each one in a single transaction -
     * mentions, reactions and the comment row itself - each with a {@code comment.purged} outbox event.
     *
     * @param now       the purge cutoff; only comments whose {@code purge_after} is at or before this are eligible
     * @param batchSize maximum number of comments claimed in this transaction
     * @return number of comments purged (0 when nothing was eligible)
     */
    @Transactional
    public int purgeCommentBatch(Instant now, int batchSize) {
        List<IssueCommentEntity> claimed = retentionPurgeMapper.selectExpiredCommentsForPurge(now, batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        for (IssueCommentEntity comment : claimed) {
            purgeCommentAggregate(comment);
        }
        return claimed.size();
    }

    private void purgeCommentAggregate(IssueCommentEntity comment) {
        UUID commentId = comment.getId();
        retentionPurgeMapper.deleteCommentMentionsByComment(commentId);
        retentionPurgeMapper.deleteCommentReactionsByComment(commentId);
        retentionPurgeMapper.deleteIssueCommentById(commentId);

        outboxEventPublisher.publishEvent("comment.purged",
                new ResourceLifecycleEventPayload("Comment", comment.getId(), comment.getWorkspaceId(),
                        comment.getProjectId(), comment.getIssueId(), null,
                        "PURGED", comment.getLifecycleVersion() + 1, comment.getDeletedAt(), comment.getPurgeAfter()));
    }

    // ============================ Issue State (batch per transaction) ============================

    /**
     * Claims up to {@code batchSize} expired issue states and deletes each one in a single transaction,
     * emitting an {@code issue_state.purged} outbox event per state.
     *
     * @param now       the purge cutoff; only states whose {@code purge_after} is at or before this are eligible
     * @param batchSize maximum number of states claimed in this transaction
     * @return number of states purged (0 when nothing was eligible)
     */
    @Transactional
    public int purgeStateBatch(Instant now, int batchSize) {
        List<IssueStateEntity> claimed = retentionPurgeMapper.selectExpiredStatesForPurge(now, batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        for (IssueStateEntity state : claimed) {
            retentionPurgeMapper.deleteIssueStateById(state.getId());
            outboxEventPublisher.publishEvent("issue_state.purged",
                    new ResourceLifecycleEventPayload("IssueState", state.getId(), null, state.getProjectId(),
                            state.getProjectId(), null,
                            "PURGED", state.getLifecycleVersion() + 1, state.getDeletedAt(), state.getPurgeAfter()));
        }
        return claimed.size();
    }

    // ============================ Issue Label (batch per transaction) ============================

    /**
     * Claims up to {@code batchSize} expired issue labels and purges each one in a single transaction -
     * the label's {@code issue_label_relations} (retained across its soft-delete window) then the label
     * row itself - each with an {@code issue_label.purged} outbox event.
     *
     * @param now       the purge cutoff; only labels whose {@code purge_after} is at or before this are eligible
     * @param batchSize maximum number of labels claimed in this transaction
     * @return number of labels purged (0 when nothing was eligible)
     */
    @Transactional
    public int purgeLabelBatch(Instant now, int batchSize) {
        List<IssueLabelEntity> claimed = retentionPurgeMapper.selectExpiredLabelsForPurge(now, batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        for (IssueLabelEntity label : claimed) {
            // issue_label_relations were retained across the label's soft-delete window; removed now.
            retentionPurgeMapper.deleteIssueLabelRelationsByLabel(label.getId());
            retentionPurgeMapper.deleteIssueLabelById(label.getId());
            outboxEventPublisher.publishEvent("issue_label.purged",
                    new ResourceLifecycleEventPayload("IssueLabel", label.getId(), null, label.getProjectId(),
                            label.getProjectId(), null,
                            "PURGED", label.getLifecycleVersion() + 1, label.getDeletedAt(), label.getPurgeAfter()));
        }
        return claimed.size();
    }
}
