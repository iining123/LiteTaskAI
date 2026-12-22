package com.litetask.core.integration;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared insert / count / cleanup helpers for the retention-purge integration tests. Each test
 * builds a full Issue aggregate under a unique workspace and {@link #cleanupWorkspace(UUID)} removes
 * every row afterwards so leftover expired Issues never bleed into another test's purgeBatch call.
 *
 * <p>Concrete subclasses extend {@link BaseIntegrationTest} (via this class) and are deliberately
 * NOT {@code @Transactional}: purgeBatch must run in its own transaction, and the concurrent-claim
 * test's raw JDBC connections must see committed data.
 */
abstract class RetentionPurgeTestSupport extends BaseIntegrationTest {

    protected static final Instant NOW = Instant.parse("2026-02-20T03:17:00Z");
    protected static final Instant EXPIRED_DELETED_AT = NOW.minusSeconds(2 * 24 * 60 * 60);
    protected static final Instant EXPIRED_PURGE_AFTER = NOW.minusSeconds(24 * 60 * 60);
    protected static final Instant FUTURE_PURGE_AFTER = NOW.plusSeconds(30 * 24 * 60 * 60);

    @Autowired protected JdbcTemplate jdbcTemplate;
    protected final List<UUID> createdWorkspaces = new ArrayList<>();
    protected final AtomicInteger issueCounter = new AtomicInteger();

    @AfterEach
    void cleanupWorkspaces() {
        for (UUID workspaceId : createdWorkspaces) {
            cleanupWorkspace(workspaceId);
        }
        createdWorkspaces.clear();
    }

    protected UUID insertWorkspace() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.workspaces (id, name, owner_id, deleted, created_at, updated_at) "
                        + "VALUES (?, ?, ?, false, now(), now())",
                id, "purge-ws-" + id, UUID.randomUUID());
        createdWorkspaces.add(id);
        return id;
    }

    protected UUID insertProject(UUID workspaceId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.projects (id, workspace_id, name, identifier, status, deleted, "
                        + "issue_number_counter, created_at, updated_at) VALUES (?, ?, ?, ?, 'ACTIVE', false, 0, now(), now())",
                id, workspaceId, "proj-" + id, ident(id));
        return id;
    }

    protected UUID insertSoftDeletedProject(UUID workspaceId) {
        UUID id = insertProject(workspaceId);
        jdbcTemplate.update(
                "UPDATE core.projects SET deleted = true, deleted_at = ?, purge_after = ?, lifecycle_version = 1 "
                        + "WHERE id = ?",
                Timestamp.from(EXPIRED_DELETED_AT), Timestamp.from(EXPIRED_PURGE_AFTER), id);
        return id;
    }

    protected UUID insertSoftDeletedWorkspace() {
        UUID id = insertWorkspace();
        jdbcTemplate.update(
                "UPDATE core.workspaces SET deleted = true, deleted_at = ?, purge_after = ?, lifecycle_version = 1 "
                        + "WHERE id = ?",
                Timestamp.from(EXPIRED_DELETED_AT), Timestamp.from(EXPIRED_PURGE_AFTER), id);
        return id;
    }

    protected UUID insertSoftDeletedComment(UUID workspaceId, UUID projectId, UUID issueId) {
        UUID commentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.issue_comments (id, workspace_id, project_id, issue_id, content, created_by, "
                        + "deleted, deleted_at, purge_after, lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'body', ?, true, ?, ?, 1, now(), now())",
                commentId, workspaceId, projectId, issueId, UUID.randomUUID(),
                Timestamp.from(EXPIRED_DELETED_AT), Timestamp.from(EXPIRED_PURGE_AFTER));
        return commentId;
    }

    /** issue_states has no `deleted` boolean column; only the lifecycle columns are set. */
    protected UUID insertSoftDeletedState(UUID projectId) {
        UUID stateId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.issue_states (id, project_id, name, category, color, sort_order, is_default, "
                        + "deleted_at, purge_after, lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'BACKLOG', '#fff', 1000, false, ?, ?, 1, now(), now())",
                stateId, projectId, "state-" + stateId,
                Timestamp.from(EXPIRED_DELETED_AT), Timestamp.from(EXPIRED_PURGE_AFTER));
        return stateId;
    }

    /** issue_labels has no `deleted` boolean column; only the lifecycle columns are set. */
    protected UUID insertSoftDeletedLabel(UUID projectId) {
        UUID labelId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.issue_labels (id, project_id, name, color, "
                        + "deleted_at, purge_after, lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '#fff', ?, ?, 1, now(), now())",
                labelId, projectId, "label-" + labelId,
                Timestamp.from(EXPIRED_DELETED_AT), Timestamp.from(EXPIRED_PURGE_AFTER));
        return labelId;
    }

    protected void insertLabelRelation(UUID issueId, UUID labelId) {
        jdbcTemplate.update(
                "INSERT INTO core.issue_label_relations (id, issue_id, label_id, created_at, updated_at) "
                        + "VALUES (?, ?, ?, now(), now())",
                UUID.randomUUID(), issueId, labelId);
    }

    protected UUID insertSoftDeletedIssue(UUID workspaceId, UUID projectId, Instant deletedAt, Instant purgeAfter) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.issues (id, workspace_id, project_id, number, title, state_id, created_by, "
                        + "deleted, deleted_at, deleted_by, purge_after, lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, true, ?, ?, ?, 1, now(), now())",
                id, workspaceId, projectId, issueCounter.incrementAndGet(), "purge-issue-" + id,
                UUID.randomUUID(), UUID.randomUUID(),
                Timestamp.from(deletedAt), UUID.randomUUID(), Timestamp.from(purgeAfter));
        return id;
    }

    /** An ACTIVE issue (deleted_at IS NULL) - the parent for comment/state/label purge tests. */
    protected UUID insertActiveIssue(UUID workspaceId, UUID projectId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO core.issues (id, workspace_id, project_id, number, title, state_id, created_by, "
                        + "deleted, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, false, now(), now())",
                id, workspaceId, projectId, issueCounter.incrementAndGet(), "issue-" + id,
                UUID.randomUUID(), UUID.randomUUID());
        return id;
    }

    /** Inserts one row in every child table of the Issue aggregate, returns the comment id. */
    protected UUID insertIssueChildren(UUID issueId, UUID workspaceId, UUID projectId) {
        UUID userId = UUID.randomUUID();
        UUID labelId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();

        jdbcTemplate.update(
                "INSERT INTO core.issue_comments (id, workspace_id, project_id, issue_id, content, created_by, "
                        + "deleted, created_at, updated_at) VALUES (?, ?, ?, ?, 'body', ?, false, now(), now())",
                commentId, workspaceId, projectId, issueId, userId);
        jdbcTemplate.update(
                "INSERT INTO core.comment_mentions (id, comment_id, issue_id, mentioned_user_id, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, now(), now())",
                UUID.randomUUID(), commentId, issueId, userId);
        jdbcTemplate.update(
                "INSERT INTO core.comment_reactions (id, comment_id, user_id, emoji, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '+1', now(), now())",
                UUID.randomUUID(), commentId, userId);
        jdbcTemplate.update(
                "INSERT INTO core.issue_assignees (id, issue_id, user_id, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                UUID.randomUUID(), issueId, userId);
        jdbcTemplate.update(
                "INSERT INTO core.issue_labels (id, project_id, name, color, created_at, updated_at) VALUES (?, ?, ?, '#fff', now(), now())",
                labelId, projectId, "label-" + labelId);
        jdbcTemplate.update(
                "INSERT INTO core.issue_label_relations (id, issue_id, label_id, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                UUID.randomUUID(), issueId, labelId);
        jdbcTemplate.update(
                "INSERT INTO core.issue_subscribers (id, issue_id, user_id, source, created_at, updated_at) VALUES (?, ?, ?, 'CREATOR', now(), now())",
                UUID.randomUUID(), issueId, userId);
        jdbcTemplate.update(
                "INSERT INTO core.issue_activities (id, issue_id, actor_id, activity_type, created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'CREATED', now(), now())",
                UUID.randomUUID(), issueId, userId);
        return commentId;
    }

    protected long countIssues(UUID issueId) {
        Long c = jdbcTemplate.queryForObject("SELECT count(*) FROM issues WHERE id = ?", Long.class, issueId);
        return c == null ? 0 : c;
    }

    protected long countRows(String table, String column, UUID value) {
        Long c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Long.class, value);
        return c == null ? 0 : c;
    }

    protected long countOutbox(UUID aggregateId, String eventType) {
        Long c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM local_outbox_events WHERE aggregate_id = ? AND event_type = ?",
                Long.class, aggregateId, eventType);
        return c == null ? 0 : c;
    }

    private static String ident(UUID id) {
        return id.toString().replace("-", "").substring(0, 6).toUpperCase();
    }

    private void cleanupWorkspace(UUID workspaceId) {
        jdbcTemplate.update("DELETE FROM comment_mentions WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM comment_reactions WHERE comment_id IN (SELECT id FROM issue_comments WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?))", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_comments WHERE workspace_id = ?", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_assignees WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_label_relations WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_subscribers WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_activities WHERE issue_id IN (SELECT id FROM issues WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM issues WHERE workspace_id = ?", workspaceId);
        jdbcTemplate.update("DELETE FROM local_outbox_events WHERE workspace_id = ?", workspaceId);
        jdbcTemplate.update("DELETE FROM issue_labels WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM project_members WHERE project_id IN (SELECT id FROM projects WHERE workspace_id = ?)", workspaceId);
        jdbcTemplate.update("DELETE FROM projects WHERE workspace_id = ?", workspaceId);
        jdbcTemplate.update("DELETE FROM workspace_members WHERE workspace_id = ?", workspaceId);
        jdbcTemplate.update("DELETE FROM workspaces WHERE id = ?", workspaceId);
    }
}
