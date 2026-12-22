package com.litetask.core.integration;

import com.litetask.core.application.retention.RetentionPurgeBatchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for the non-Issue purge levels (plan §8.2 / §8.3): Workspace, Project, Comment,
 * State, Label. Each verifies the candidate is claimed only when its parents are active, the full
 * aggregate subtree is physically deleted (no orphans), and the {@code *.purged} outbox event is
 * written in the same transaction. Mirrors {@link RetentionPurgeIntegrationTest} (Issue level).
 */
class RetentionPurgeAggregateIntegrationTest extends RetentionPurgeTestSupport {

    @Autowired
    private RetentionPurgeBatchService purgeBatchService;

    // ---- Workspace (top-level: deletes the full tree) ----

    @Test
    void purgeWorkspaceBatch_expiredWorkspace_purgesEntireTreeAndWritesOutbox() {
        UUID workspaceId = insertSoftDeletedWorkspace();
        UUID projectId = insertProject(workspaceId);          // active project under the deleted ws
        UUID issueId = insertActiveIssue(workspaceId, projectId);
        insertIssueChildren(issueId, workspaceId, projectId); // comments/relations/activities/etc.

        int purged = purgeBatchService.purgeWorkspaceBatch(NOW);

        assertEquals(1, purged);
        assertEquals(0, countRows("workspaces", "id", workspaceId));
        assertEquals(0, countRows("projects", "id", projectId));
        assertEquals(0, countRows("issues", "id", issueId));
        assertEquals(0, countRows("issue_comments", "workspace_id", workspaceId));
        assertEquals(0, countRows("issue_labels", "project_id", projectId));
        assertEquals(0, countRows("issue_states", "project_id", projectId));
        assertEquals(1, countOutbox(workspaceId, "workspace.purged"));
    }

    @Test
    void purgeWorkspaceBatch_nothingExpired_returnsZero() {
        assertEquals(0, purgeBatchService.purgeWorkspaceBatch(NOW));
    }

    // ---- Project (parent workspace must be active) ----

    @Test
    void purgeProjectBatch_expiredProjectWithActiveWorkspace_purgesTreeAndWritesOutbox() {
        UUID workspaceId = insertWorkspace();                 // active
        UUID projectId = insertSoftDeletedProject(workspaceId);
        UUID issueId = insertActiveIssue(workspaceId, projectId);
        insertIssueChildren(issueId, workspaceId, projectId);

        int purged = purgeBatchService.purgeProjectBatch(NOW);

        assertEquals(1, purged);
        assertEquals(0, countRows("projects", "id", projectId));
        assertEquals(0, countRows("issues", "id", issueId));
        assertEquals(0, countRows("issue_comments", "project_id", projectId));
        assertEquals(0, countRows("issue_labels", "project_id", projectId));
        assertEquals(0, countRows("issue_states", "project_id", projectId));
        assertEquals(1, countRows("workspaces", "id", workspaceId), "workspace must remain");
        assertEquals(1, countOutbox(projectId, "project.purged"));
    }

    @Test
    void purgeProjectBatch_expiredProjectUnderDeletedWorkspace_isNotClaimed() {
        UUID workspaceId = insertSoftDeletedWorkspace();      // deleted -> project left for ws purge
        UUID projectId = insertSoftDeletedProject(workspaceId);

        assertEquals(0, purgeBatchService.purgeProjectBatch(NOW));
        assertEquals(1, countRows("projects", "id", projectId), "project must remain (claimed by workspace purge)");
    }

    // ---- Comment (parent issue/project/workspace must be active) ----

    @Test
    void purgeCommentBatch_expiredCommentWithActiveParents_purgesCommentAndWritesOutbox() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertActiveIssue(workspaceId, projectId);
        UUID commentId = insertSoftDeletedComment(workspaceId, projectId, issueId);
        // mentions + reactions on the comment
        jdbcTemplate.update("INSERT INTO core.comment_mentions (id, comment_id, issue_id, mentioned_user_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, now(), now())", UUID.randomUUID(), commentId, issueId, UUID.randomUUID());
        jdbcTemplate.update("INSERT INTO core.comment_reactions (id, comment_id, user_id, emoji, created_at, updated_at) "
                + "VALUES (?, ?, ?, '+1', now(), now())", UUID.randomUUID(), commentId, UUID.randomUUID());

        int purged = purgeBatchService.purgeCommentBatch(NOW, 10);

        assertEquals(1, purged);
        assertEquals(0, countRows("issue_comments", "id", commentId));
        assertEquals(0, countRows("comment_mentions", "comment_id", commentId));
        assertEquals(0, countRows("comment_reactions", "comment_id", commentId));
        assertEquals(1, countRows("issues", "id", issueId), "parent issue must remain");
        assertEquals(1, countOutbox(commentId, "comment.purged"));
    }

    @Test
    void purgeCommentBatch_expiredCommentUnderDeletedIssue_isNotClaimed() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);
        UUID commentId = insertSoftDeletedComment(workspaceId, projectId, issueId);

        assertEquals(0, purgeBatchService.purgeCommentBatch(NOW, 10));
        assertEquals(1, countRows("issue_comments", "id", commentId), "comment left for the issue purge");
    }

    // ---- State ----

    @Test
    void purgeStateBatch_expiredState_purgesAndWritesOutbox() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID stateId = insertSoftDeletedState(projectId);

        int purged = purgeBatchService.purgeStateBatch(NOW, 10);

        assertEquals(1, purged);
        assertEquals(0, countRows("issue_states", "id", stateId));
        assertEquals(1, countOutbox(stateId, "issue_state.purged"));
    }

    @Test
    void purgeStateBatch_expiredStateUnderDeletedProject_isNotClaimed() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertSoftDeletedProject(workspaceId);
        UUID stateId = insertSoftDeletedState(projectId);

        assertEquals(0, purgeBatchService.purgeStateBatch(NOW, 10));
        assertEquals(1, countRows("issue_states", "id", stateId));
    }

    // ---- Label (relations retained across soft-delete, removed on purge) ----

    @Test
    void purgeLabelBatch_expiredLabel_purgesLabelAndRelationsAndWritesOutbox() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertActiveIssue(workspaceId, projectId);
        UUID labelId = insertSoftDeletedLabel(projectId);
        insertLabelRelation(issueId, labelId); // relation retained across the label's soft-delete window

        int purged = purgeBatchService.purgeLabelBatch(NOW, 10);

        assertEquals(1, purged);
        assertEquals(0, countRows("issue_labels", "id", labelId));
        assertEquals(0, countRows("issue_label_relations", "label_id", labelId));
        assertEquals(1, countOutbox(labelId, "issue_label.purged"));
    }
}
