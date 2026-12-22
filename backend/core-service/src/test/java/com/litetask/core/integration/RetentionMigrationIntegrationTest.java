package com.litetask.core.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Integration test for the V6 retention Expand migration ({@code V6__retention_expand.sql}).
 *
 * <p>This test does NOT start the Spring context (so it cannot rely on Spring Boot's auto Flyway).
 * Instead it drives Flyway programmatically against a Testcontainers PostgreSQL instance, which is
 * the only way to assert the {@code UPDATE ... WHERE deleted = true} backfill: that backfill runs
 * at migration time, so V6 must execute AFTER legacy {@code deleted = true} rows already exist. We
 * achieve that by migrating to V5 only, inserting legacy rows, then migrating the rest (V6).
 *
 * <p>The {@link PostgreSQLContainer} is an instance field (not static) so each test method gets a
 * fresh database with a clean Flyway history - the backfill test must start from an un-migrated
 * schema, while the schema/active-row test migrates straight to latest.
 */
@Testcontainers(disabledWithoutDocker = true)
class RetentionMigrationIntegrationTest {

    private static final long THIRTY_DAYS_SECONDS = 30L * 24 * 60 * 60;

    private static final String[][] RETENTION_TABLES_AND_INDEXES = {
            {"workspaces", "idx_workspaces_purge_due"},
            {"projects", "idx_projects_purge_due"},
            {"issues", "idx_issues_purge_due"},
            {"issue_comments", "idx_issue_comments_purge_due"},
            {"issue_states", "idx_issue_states_purge_due"},
            {"issue_labels", "idx_issue_labels_purge_due"},
    };

    private static final String[] RETENTION_COLUMNS = {
            "deleted_at", "deleted_by", "purge_after", "lifecycle_version"
    };

    // Instance (not static) so each test method gets a fresh container with a clean Flyway history;
    // the backfill test must start from an un-migrated schema. Built via a helper so the container
    // reference is held in a local variable (avoids a spurious resource-leak warning on the fluent
    // `new ...().withX(...)` chain). Testcontainers' @Container extension starts/stops it per test.
    @Container
    private final PostgreSQLContainer<?> postgres = createPostgres();

    private static PostgreSQLContainer<?> createPostgres() {
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:15-alpine");
        container.withDatabaseName("litetask_backend");
        container.withUsername("litetask");
        container.withPassword("litetask_test");
        return container;
    }

    private final AtomicInteger issueNumber = new AtomicInteger(1);

    private Flyway flyway(String target) {
        var configure = Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas("core")
                .locations("classpath:db/migration")
                .baselineOnMigrate(true);
        if (target != null) {
            configure.target(target);
        }
        return configure.load();
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    // -------------------------------------------------------------------------------------
    // Test 1: fresh (empty) DB -> V6 applies, schema is correct, active rows keep NULL/0.
    // -------------------------------------------------------------------------------------

    @Test
    void freshDatabaseAppliesV6AndActiveRowsHaveNullRetentionFields() throws SQLException {
        // Empty DB: full migration V1..V6 (+ V900 test schema) must apply cleanly.
        Flyway flyway = flyway(null);
        flyway.migrate();

        // Requirement: both empty and legacy DBs must pass Flyway validation repeatedly.
        assertTrue(flyway.validateWithResult().validationSuccessful,
                "flyway validate must pass on a freshly migrated empty database");

        try (Connection c = connect()) {
            // Schema: every retention column and purge_due partial index exists on all 6 tables.
            for (String[] tableAndIndex : RETENTION_TABLES_AND_INDEXES) {
                String table = tableAndIndex[0];
                String index = tableAndIndex[1];
                for (String column : RETENTION_COLUMNS) {
                    assertColumnExists(c, table, column);
                }
                assertPurgeDueIndexExists(c, table, index);
            }

            // Insert one ACTIVE row per table via the legacy `deleted` column path (issue_states /
            // issue_labels have no `deleted` column). New columns are omitted, so they take their
            // active defaults: deleted_at/purge_after/deleted_by NULL, lifecycle_version 0.
            UUID wsId = insertWorkspace(c, false);
            UUID projId = insertProject(c, wsId, false);
            UUID stateId = insertState(c, projId);
            UUID labelId = insertLabel(c, projId);
            UUID issueId = insertIssue(c, wsId, projId, stateId, false);
            UUID commentId = insertComment(c, wsId, projId, issueId, false);

            assertActiveRetention(c, "workspaces", wsId);
            assertActiveRetention(c, "projects", projId);
            assertActiveRetention(c, "issues", issueId);
            assertActiveRetention(c, "issue_comments", commentId);
            assertActiveRetention(c, "issue_states", stateId);
            assertActiveRetention(c, "issue_labels", labelId);
        }
    }

    // -------------------------------------------------------------------------------------
    // Test 2: legacy `deleted = true` rows are backfilled with a fresh 30-day purge window.
    // -------------------------------------------------------------------------------------

    @Test
    void legacyDeletedRowsBackfilledWithFresh30DayPurgeWindow() throws SQLException {
        // 1. Migrate ONLY up to V5 (pre-retention schema) so legacy rows can be created without the
        //    new columns existing yet.
        flyway("5").migrate();

        UUID wsActive;
        UUID wsLegacy;
        UUID projActive;
        UUID projLegacy;
        UUID issueActive;
        UUID issueLegacy;
        UUID commentActive;
        UUID commentLegacy;

        try (Connection c = connect()) {
            // Legacy active rows (deleted = false) and soft-deleted rows (deleted = true). The
            // deleted rows must NOT yet carry deleted_at (the column does not exist pre-V6).
            wsActive = insertWorkspace(c, false);
            wsLegacy = insertWorkspace(c, true);

            projActive = insertProject(c, wsActive, false);
            projLegacy = insertProject(c, wsLegacy, true);

            UUID stateActive = insertState(c, projActive);
            UUID stateLegacy = insertState(c, projLegacy);

            issueActive = insertIssue(c, wsActive, projActive, stateActive, false);
            issueLegacy = insertIssue(c, wsLegacy, projLegacy, stateLegacy, true);

            commentActive = insertComment(c, wsActive, projActive, issueActive, false);
            commentLegacy = insertComment(c, wsLegacy, projLegacy, issueLegacy, true);
        }

        // 2. Apply V6: the backfill UPDATE stamps deleted_at at migration time and resets
        //    purge_after to a fresh 30-day window from that instant.
        Instant beforeV6 = Instant.now();
        Flyway flyway = flyway(null);
        flyway.migrate();
        Instant afterV6 = Instant.now();

        // Legacy DB must also pass validation after V6.
        assertTrue(flyway.validateWithResult().validationSuccessful,
                "flyway validate must pass on a legacy database after V6 backfill");

        try (Connection c = connect()) {
            // Legacy deleted=true rows: deleted_at ~= V6 execution time, purge_after = deleted_at +
            // exactly 30 days, lifecycle_version = 1, deleted_by stays NULL.
            assertBackfilledRetention(c, "workspaces", wsLegacy, beforeV6, afterV6);
            assertBackfilledRetention(c, "projects", projLegacy, beforeV6, afterV6);
            assertBackfilledRetention(c, "issues", issueLegacy, beforeV6, afterV6);
            assertBackfilledRetention(c, "issue_comments", commentLegacy, beforeV6, afterV6);

            // Requirement #1: V6 must NOT drop or rewrite the legacy `deleted` flag - backfilled rows
            // keep deleted=true so existing `deleted = false` reads stay correct until Release B.
            assertLegacyDeletedFlagStillTrue(c, "workspaces", wsLegacy);
            assertLegacyDeletedFlagStillTrue(c, "projects", projLegacy);
            assertLegacyDeletedFlagStillTrue(c, "issues", issueLegacy);
            assertLegacyDeletedFlagStillTrue(c, "issue_comments", commentLegacy);

            // Active rows are untouched by the backfill: retention fields stay NULL/0.
            assertActiveRetention(c, "workspaces", wsActive);
            assertActiveRetention(c, "projects", projActive);
            assertActiveRetention(c, "issues", issueActive);
            assertActiveRetention(c, "issue_comments", commentActive);
        }
    }

    // -------------------------------------------------------------------------------------
    // Test 3: the CHECK constraint rejects inconsistent retention state.
    // -------------------------------------------------------------------------------------

    @Test
    void checkConstraintRejectsInconsistentRetentionState() throws SQLException {
        flyway(null).migrate();

        UUID wsId;
        try (Connection c = connect()) {
            wsId = insertWorkspace(c, false);
        }

        // deleted_at set but purge_after NULL -> violates (both must be NULL or both set).
        expectCheckViolation(
                "deleted_at set with purge_after NULL",
                "UPDATE core.workspaces SET deleted_at = now(), purge_after = NULL WHERE id = ?",
                wsId);

        // purge_after earlier than deleted_at -> violates (purge_after >= deleted_at).
        expectCheckViolation(
                "purge_after before deleted_at",
                "UPDATE core.workspaces SET deleted_at = now(), purge_after = now() - INTERVAL '1 day' WHERE id = ?",
                wsId);

        // Consistent write (both set, purge_after >= deleted_at) must succeed.
        try (Connection c = connect();
             PreparedStatement ps = c.prepareStatement(
                     "UPDATE core.workspaces SET deleted_at = now(), "
                     + "purge_after = now() + INTERVAL '7 days', lifecycle_version = 1 WHERE id = ?")) {
            ps.setObject(1, wsId);
            assertEquals(1, ps.executeUpdate(), "a consistent retention write should succeed");
        }
    }

    // -------------------------------------------------------------------------------------
    // Assertions / helpers
    // -------------------------------------------------------------------------------------

    private record RetentionRow(Instant deletedAt, Instant purgeAfter, Object deletedBy,
                                 long lifecycleVersion) {
    }

    private RetentionRow loadRetention(Connection c, String table, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT deleted_at, purge_after, deleted_by, lifecycle_version FROM core." + table + " WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "row " + id + " should exist in core." + table);
                java.sql.Timestamp deletedAt = rs.getTimestamp(1);
                java.sql.Timestamp purgeAfter = rs.getTimestamp(2);
                return new RetentionRow(
                        deletedAt == null ? null : deletedAt.toInstant(),
                        purgeAfter == null ? null : purgeAfter.toInstant(),
                        rs.getObject(3),
                        rs.getLong(4));
            }
        }
    }

    private void assertActiveRetention(Connection c, String table, UUID id) throws SQLException {
        RetentionRow r = loadRetention(c, table, id);
        assertNull(r.deletedAt(), "active core." + table + " deleted_at must be NULL");
        assertNull(r.purgeAfter(), "active core." + table + " purge_after must be NULL");
        assertNull(r.deletedBy(), "active core." + table + " deleted_by must be NULL");
        assertEquals(0L, r.lifecycleVersion(),
                "active core." + table + " lifecycle_version must be 0");
    }

    private void assertBackfilledRetention(Connection c, String table, UUID id,
                                           Instant beforeV6, Instant afterV6) throws SQLException {
        RetentionRow r = loadRetention(c, table, id);
        assertNotNull(r.deletedAt(), "backfilled core." + table + " deleted_at must be set");
        assertNotNull(r.purgeAfter(), "backfilled core." + table + " purge_after must be set");

        // deleted_at is stamped at V6 execution time, which is bracketed by beforeV6/afterV6. A few
        // seconds of tolerance covers any JVM/container clock skew.
        assertFalse(r.deletedAt().isBefore(beforeV6.minusSeconds(5)),
                "backfilled core." + table + " deleted_at " + r.deletedAt()
                + " should be >= V6 start " + beforeV6);
        assertFalse(r.deletedAt().isAfter(afterV6.plusSeconds(5)),
                "backfilled core." + table + " deleted_at " + r.deletedAt()
                + " should be <= V6 end " + afterV6);

        // purge_after = deleted_at + exactly 30 days. now() is the transaction timestamp, so every
        // call within this one Flyway transaction returns the same instant; the +/-1s guards against
        // sub-second truncation when converting TIMESTAMPTZ -> Instant.
        long deltaSeconds = Duration.between(r.deletedAt(), r.purgeAfter()).toSeconds();
        assertTrue(Math.abs(deltaSeconds - THIRTY_DAYS_SECONDS) <= 1L,
                "backfilled core." + table + " purge_after must be deleted_at + 30 days"
                + " (got delta=" + deltaSeconds + "s)");

        assertNull(r.deletedBy(), "backfilled core." + table + " deleted_by must stay NULL");
        assertEquals(1L, r.lifecycleVersion(),
                "backfilled core." + table + " lifecycle_version must be 1");
    }

    private void assertLegacyDeletedFlagStillTrue(Connection c, String table, UUID id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT deleted FROM core." + table + " WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "row " + id + " should exist in core." + table);
                assertTrue(rs.getBoolean(1),
                        "core." + table + " legacy deleted=true row must keep deleted=true after V6 backfill");
            }
        }
    }

    private void assertColumnExists(Connection c, String table, String column) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM information_schema.columns "
                + "WHERE table_schema = 'core' AND table_name = ? AND column_name = ?")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(),
                        "core." + table + "." + column + " should exist after V6");
            }
        }
    }

    private void assertPurgeDueIndexExists(Connection c, String table, String indexName) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'core' AND tablename = ? AND indexname = ?")) {
            ps.setString(1, table);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(),
                        "partial index " + indexName + " should exist on core." + table);
                String indexdef = rs.getString(1);
                assertTrue(indexdef.contains("deleted_at IS NOT NULL"),
                        indexName + " should be a partial index WHERE deleted_at IS NOT NULL (got: " + indexdef + ")");
            }
        }
    }

    private void expectCheckViolation(String label, String sql, UUID id) {
        // Each attempt runs on its own connection so a prior CHECK failure (which aborts that
        // connection's transaction) cannot leak into the next assertion.
        SQLException ex = assertThrows(SQLException.class, () -> {
            try (Connection c = connect();
                 PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setObject(1, id);
                ps.executeUpdate();
            }
        }, label + " should violate the retention CHECK constraint");
        assertTrue(ex.getMessage().toLowerCase().contains("ck_workspaces_retention")
                        || ex.getMessage().toLowerCase().contains("check"),
                label + ": expected a CHECK constraint violation, got: " + ex.getMessage());
    }

    // ---- INSERT helpers (touch only pre-V6 columns, so they work both before and after V6) ----

    private UUID insertWorkspace(Connection c, boolean deleted) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.workspaces (id, name, owner_id, deleted, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setString(2, "ws-" + id);
            ps.setObject(3, UUID.randomUUID());
            ps.setBoolean(4, deleted);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertProject(Connection c, UUID workspaceId, boolean deleted) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.projects (id, workspace_id, name, identifier, deleted, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setObject(2, workspaceId);
            ps.setString(3, "proj-" + id);
            // identifier is VARCHAR(32) and unique per workspace; 8 hex chars keeps it short and unique.
            ps.setString(4, "ID" + id.toString().replace("-", "").substring(0, 8));
            ps.setBoolean(5, deleted);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertState(Connection c, UUID projectId) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.issue_states (id, project_id, name, category, sort_order, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setObject(2, projectId);
            ps.setString(3, "TODO");
            ps.setString(4, "TODO");
            ps.setInt(5, 1);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertLabel(Connection c, UUID projectId) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.issue_labels (id, project_id, name, created_at, updated_at) "
                + "VALUES (?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setObject(2, projectId);
            ps.setString(3, "label-" + id);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertIssue(Connection c, UUID workspaceId, UUID projectId, UUID stateId, boolean deleted)
            throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.issues (id, workspace_id, project_id, number, title, state_id, "
                + "created_by, deleted, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setObject(2, workspaceId);
            ps.setObject(3, projectId);
            ps.setInt(4, issueNumber.getAndIncrement()); // unique per project
            ps.setString(5, "issue-" + id);
            ps.setObject(6, stateId);
            ps.setObject(7, UUID.randomUUID());
            ps.setBoolean(8, deleted);
            ps.executeUpdate();
        }
        return id;
    }

    private UUID insertComment(Connection c, UUID workspaceId, UUID projectId, UUID issueId, boolean deleted)
            throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO core.issue_comments (id, workspace_id, project_id, issue_id, content, "
                + "created_by, deleted, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, now(), now())")) {
            ps.setObject(1, id);
            ps.setObject(2, workspaceId);
            ps.setObject(3, projectId);
            ps.setObject(4, issueId);
            ps.setString(5, "comment body");
            ps.setObject(6, UUID.randomUUID());
            ps.setBoolean(7, deleted);
            ps.executeUpdate();
        }
        return id;
    }
}
