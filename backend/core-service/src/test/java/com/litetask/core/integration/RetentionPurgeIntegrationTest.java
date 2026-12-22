package com.litetask.core.integration;

import com.litetask.core.application.retention.RetentionPurgeBatchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the Issue physical-purge path (task card C #9): not-expired, expired,
 * parent-deleted (not claimed), no-orphan-rows, and two-real-PostgreSQL-transactions concurrent
 * claim (SKIP LOCKED). The failure-rollback test lives in {@link RetentionPurgeRollbackIntegrationTest}.
 */
class RetentionPurgeIntegrationTest extends RetentionPurgeTestSupport {

    @Autowired private RetentionPurgeBatchService purgeBatchService;
    @Autowired private DataSource dataSource;

    // -------------------------------------------------------------------------------------
    // not-expired / expired / deleted-parent
    // -------------------------------------------------------------------------------------

    @Test
    void purgeBatch_notExpiredIssue_isNotClaimed() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, FUTURE_PURGE_AFTER);

        int purged = purgeBatchService.purgeIssueBatch(NOW, 10);

        assertEquals(0, purged, "an Issue whose purge_after > now must not be claimed");
        assertEquals(1, countIssues(issueId));
    }

    @Test
    void purgeBatch_expiredIssueWithActiveParent_isPurgedAndWritesOutbox() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);

        int purged = purgeBatchService.purgeIssueBatch(NOW, 10);

        assertEquals(1, purged);
        assertEquals(0, countIssues(issueId), "the expired Issue must be physically deleted");

        // issue.purged outbox event written in the same transaction, typed (not "Unknown").
        java.util.Map<String, Object> outbox = jdbcTemplate.queryForMap(
                "SELECT event_type, aggregate_type, workspace_id, project_id FROM local_outbox_events "
                        + "WHERE aggregate_id = ? AND event_type = 'issue.purged'", issueId);
        assertEquals("issue.purged", outbox.get("event_type"));
        assertEquals("Issue", outbox.get("aggregate_type"));
        assertEquals(workspaceId, outbox.get("workspace_id"));
        assertEquals(projectId, outbox.get("project_id"));
    }

    @Test
    void purgeBatch_expiredIssueUnderDeletedParent_isNotClaimed() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertSoftDeletedProject(workspaceId);
        // Issue is expired, but its parent Project is soft-deleted -> left for the future Project
        // aggregate purge, never claimed here (task card C #3).
        insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);

        int purged = purgeBatchService.purgeIssueBatch(NOW, 10);

        assertEquals(0, purged, "an Issue under a deleted Project must not be claimed by the Issue purge");
    }

    // -------------------------------------------------------------------------------------
    // no orphan rows
    // -------------------------------------------------------------------------------------

    @Test
    void purgeBatch_deletesEntireAggregate_leavesNoOrphanRows() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);
        UUID commentId = insertIssueChildren(issueId, workspaceId, projectId);

        int purged = purgeBatchService.purgeIssueBatch(NOW, 10);

        assertEquals(1, purged);
        // Every child table that carried this issue_id (directly or via issue_comments) is empty.
        assertEquals(0, countRows("comment_mentions", "issue_id", issueId));
        assertEquals(0, countRowsWhere("comment_reactions", "comment_id = '" + commentId + "'"));
        assertEquals(0, countRows("issue_comments", "issue_id", issueId));
        assertEquals(0, countRows("issue_assignees", "issue_id", issueId));
        assertEquals(0, countRows("issue_label_relations", "issue_id", issueId));
        assertEquals(0, countRows("issue_subscribers", "issue_id", issueId));
        assertEquals(0, countRows("issue_activities", "issue_id", issueId));
        assertEquals(0, countIssues(issueId));
    }

    // -------------------------------------------------------------------------------------
    // concurrent claim (two real PostgreSQL transactions, SKIP LOCKED)
    // -------------------------------------------------------------------------------------

    @Test
    void concurrentClaim_twoTransactionsDoNotClaimTheSameIssue() throws Exception {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issue1 = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);
        UUID issue2 = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);

        // Two independent JDBC connections = two real transactions. T1 locks issue1 (LIMIT 1) without
        // committing; T2's SKIP LOCKED claim must skip the locked issue1 and return only issue2.
        try (Connection conn1 = dataSource.getConnection();
             Connection conn2 = dataSource.getConnection()) {
            conn1.setAutoCommit(false);
            conn2.setAutoCommit(false);

            Set<UUID> claimedByT1 = claimForUpdateSkipLocked(conn1, 1);
            Set<UUID> claimedByT2 = claimForUpdateSkipLocked(conn2, 2);

            assertEquals(1, claimedByT1.size(), "T1 should lock one issue");
            UUID t1Issue = claimedByT1.iterator().next();

            // T2 must NOT have claimed the row T1 holds locked; it skips it (SKIP LOCKED) and returns
            // the other one. A plain FOR UPDATE would have BLOCKED here until T1 commits.
            assertFalse(claimedByT2.contains(t1Issue),
                    "T2 must skip the row T1 locked (SKIP LOCKED), not block on it");
            assertTrue(claimedByT2.contains(issue1.equals(t1Issue) ? issue2 : issue1),
                    "T2 should claim the other (unlocked) issue");

            conn1.commit();
            conn2.commit();
        }
    }

    private Set<UUID> claimForUpdateSkipLocked(Connection conn, int limit) throws SQLException {
        String sql = "SELECT id FROM issues "
                + "WHERE deleted_at IS NOT NULL AND purge_after <= ? "
                + "AND EXISTS (SELECT 1 FROM projects p WHERE p.id = issues.project_id AND p.deleted_at IS NULL) "
                + "AND EXISTS (SELECT 1 FROM workspaces w WHERE w.id = issues.workspace_id AND w.deleted_at IS NULL) "
                + "ORDER BY purge_after, id "
                + "LIMIT ? FOR UPDATE SKIP LOCKED";
        Set<UUID> ids = new HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(NOW));
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getObject(1, UUID.class));
                }
            }
        }
        return ids;
    }

    private long countRowsWhere(String table, String where) {
        Long c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + where, Long.class);
        return c == null ? 0 : c;
    }
}
