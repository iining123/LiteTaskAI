package com.litetask.core.integration;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for the Issue retention Mapper methods ({@link IssueMapper#softDeleteById},
 * {@link #restoreById}, {@code selectActiveByIdForUpdate}, {@code selectDeletedByIdForUpdate},
 * {@code selectTrashPage}) against a real PostgreSQL via Testcontainers.
 *
 * <p>These tests pass explicit {@link Instant} values to the Mapper (they do NOT rely on the
 * injected Clock and never sleep) so the 30-day boundary, idempotency and expiry behaviour is
 * asserted deterministically. Raw JDBC cross-checks the persisted columns so the assertions do not
 * just exercise the MyBatis type-handler round-trip.
 */
class IssueRetentionMapperIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private IssueMapper issueMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final AtomicInteger issueNumber = new AtomicInteger(1);

    private UUID insertActiveIssue(UUID projectId, UUID workspaceId, UUID createdBy) {
        UUID issueId = UUID.randomUUID();
        IssueEntity issue = new IssueEntity();
        issue.setId(issueId);
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setNumber(issueNumber.getAndIncrement());
        issue.setTitle("Issue " + issueId);
        issue.setStateId(UUID.randomUUID());
        issue.setCreatedBy(createdBy);
        issue.setDeleted(false);
        issueMapper.insert(issue);
        return issueId;
    }

    private java.util.Map<String, Object> loadRow(UUID issueId) {
        return jdbcTemplate.queryForMap(
                "SELECT deleted, deleted_at, deleted_by, purge_after, lifecycle_version FROM core.issues WHERE id = ?",
                issueId);
    }

    private static Instant toInstant(Object column) {
        return column == null ? null : ((Timestamp) column).toInstant();
    }

    @Test
    void softDeleteById_writesLifecycleFieldsAndFlipsDeletedFlag() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID createdBy = UUID.randomUUID();
        UUID issueId = insertActiveIssue(projectId, workspaceId, createdBy);
        UUID deletedBy = UUID.randomUUID();
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = deletedAt.plus(java.time.Duration.ofDays(30));
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-15T10:00:00");

        int updated = issueMapper.softDeleteById(issueId, deletedBy, deletedAt, purgeAfter, updatedAt);

        assertEquals(1, updated, "first soft delete should affect exactly one row");

        // Raw column cross-check: all four lifecycle fields written and the legacy boolean flipped.
        java.util.Map<String, Object> row = loadRow(issueId);
        assertEquals(true, row.get("deleted"), "legacy deleted flag must be flipped to true");
        assertEquals(deletedAt, toInstant(row.get("deleted_at")));
        assertEquals(deletedBy, row.get("deleted_by"));
        assertEquals(purgeAfter, toInstant(row.get("purge_after")));
        assertEquals(1L, ((Number) row.get("lifecycle_version")).longValue());

        // Normal @TableLogic reads now exclude the row; the explicit active/deleted for-update
        // selects agree on which side of the deleted_at IS NULL filter the row is on.
        assertNull(issueMapper.selectById(issueId), "selectById must not return a soft-deleted issue");
        assertNull(issueMapper.selectActiveByIdForUpdate(issueId), "active for-update must not return a soft-deleted issue");

        IssueEntity deleted = issueMapper.selectDeletedByIdForUpdate(issueId);
        assertNotNull(deleted, "deleted for-update must return the soft-deleted issue");
        assertEquals(deletedAt, deleted.getDeletedAt());
        assertEquals(purgeAfter, deleted.getPurgeAfter());
        assertEquals(deletedBy, deleted.getDeletedBy());
        assertEquals(1L, deleted.getLifecycleVersion());
    }

    @Test
    void softDeleteById_isIdempotentAndDoesNotExtendPurgeAfter() {
        UUID issueId = insertActiveIssue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        UUID deletedBy = UUID.randomUUID();
        Instant firstDeletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant firstPurgeAfter = firstDeletedAt.plus(java.time.Duration.ofDays(30));

        assertEquals(1, issueMapper.softDeleteById(issueId, deletedBy, firstDeletedAt, firstPurgeAfter,
                LocalDateTime.parse("2026-01-15T10:00:00")));

        // Repeat delete with a LATER deadline: must return 0 rows and must NOT refresh deleted_at
        // or extend purge_after (WHERE deleted_at IS NULL guard).
        Instant laterDeletedAt = firstDeletedAt.plus(java.time.Duration.ofDays(5));
        Instant laterPurgeAfter = laterDeletedAt.plus(java.time.Duration.ofDays(30));
        int repeat = issueMapper.softDeleteById(issueId, deletedBy, laterDeletedAt, laterPurgeAfter,
                LocalDateTime.parse("2026-01-20T10:00:00"));
        assertEquals(0, repeat, "repeat delete must be a no-op (0 rows)");

        java.util.Map<String, Object> row = loadRow(issueId);
        assertEquals(firstDeletedAt, toInstant(row.get("deleted_at")), "deleted_at must not be refreshed");
        assertEquals(firstPurgeAfter, toInstant(row.get("purge_after")), "purge_after must not be extended");
        assertEquals(1L, ((Number) row.get("lifecycle_version")).longValue(),
                "lifecycle_version must not be bumped by a repeat delete");
    }

    @Test
    void restoreById_clearsFieldsAndBumpsVersionOnlyBeforeDeadline() {
        UUID issueId = insertActiveIssue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = deletedAt.plus(java.time.Duration.ofDays(30)); // well in the future
        issueMapper.softDeleteById(issueId, UUID.randomUUID(), deletedAt, purgeAfter,
                LocalDateTime.parse("2026-01-15T10:00:00"));

        Instant now = Instant.parse("2026-01-20T10:00:00Z"); // now < purge_after
        int restored = issueMapper.restoreById(issueId, now, LocalDateTime.parse("2026-01-20T10:00:00"));

        assertEquals(1, restored, "restore before the deadline should affect one row");
        java.util.Map<String, Object> row = loadRow(issueId);
        assertEquals(false, row.get("deleted"), "legacy deleted flag must be cleared");
        assertNull(row.get("deleted_at"), "deleted_at must be cleared");
        assertNull(row.get("deleted_by"), "deleted_by must be cleared");
        assertNull(row.get("purge_after"), "purge_after must be cleared");
        assertEquals(2L, ((Number) row.get("lifecycle_version")).longValue(), "version must bump on restore");

        // The issue is visible to normal reads again.
        IssueEntity active = issueMapper.selectById(issueId);
        assertNotNull(active);
        assertNull(active.getDeletedAt());
    }

    @Test
    void restoreById_returnsZeroWhenExpired() {
        UUID issueId = insertActiveIssue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        // deletedAt two days ago, purgeAfter one day ago (purge_after >= deleted_at satisfies the
        // CHECK constraint, and purge_after is already in the past relative to restore-now).
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-01-16T10:00:00Z");
        issueMapper.softDeleteById(issueId, UUID.randomUUID(), deletedAt, purgeAfter,
                LocalDateTime.parse("2026-01-15T10:00:00"));

        Instant now = Instant.parse("2026-01-20T10:00:00Z"); // now >= purge_after -> expired
        int restored = issueMapper.restoreById(issueId, now, LocalDateTime.parse("2026-01-20T10:00:00"));

        assertEquals(0, restored, "expired restore must affect zero rows");
        // The row stays soft-deleted with its original deadline intact.
        java.util.Map<String, Object> row = loadRow(issueId);
        assertEquals(true, row.get("deleted"));
        assertEquals(purgeAfter, toInstant(row.get("purge_after")));
        assertEquals(1L, ((Number) row.get("lifecycle_version")).longValue());
    }

    @Test
    void selectTrashPage_returnsOnlyDeletedIssues() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID createdBy = UUID.randomUUID();

        UUID deleted1 = insertActiveIssue(projectId, workspaceId, createdBy);
        UUID deleted2 = insertActiveIssue(projectId, workspaceId, createdBy);
        UUID active = insertActiveIssue(projectId, workspaceId, createdBy);

        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = deletedAt.plus(java.time.Duration.ofDays(30));
        issueMapper.softDeleteById(deleted1, createdBy, deletedAt, purgeAfter,
                LocalDateTime.parse("2026-01-15T10:00:00"));
        issueMapper.softDeleteById(deleted2, createdBy, deletedAt, purgeAfter,
                LocalDateTime.parse("2026-01-15T10:00:00"));

        Page<IssueEntity> pageParam = new Page<>(1, 50);
        IPage<IssueEntity> trashPage = issueMapper.selectTrashPage(pageParam, projectId, null);

        List<UUID> trashIds = trashPage.getRecords().stream().map(IssueEntity::getId).collect(Collectors.toList());
        assertEquals(2, trashPage.getTotal(), "trash list should contain only the two deleted issues");
        assertTrue(trashIds.contains(deleted1));
        assertTrue(trashIds.contains(deleted2));
        assertFalse(trashIds.contains(active), "active issue must not appear in the trash list");
    }
}
