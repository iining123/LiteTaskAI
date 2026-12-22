package com.litetask.infra.integration;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.domain.file.FileBindingType;
import com.litetask.infra.domain.file.ProjectDocumentStatus;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Integration test for the Infra retention lifecycle SQL (V6 migration + soft-delete / restore /
 * trash mappers) against a real PostgreSQL via Testcontainers. Passes explicit {@link Instant}
 * values - no Clock, no sleep. Verifies that file_assets / file_bindings / project_documents all
 * carry the lifecycle columns after V6 and that the soft-delete / restore / trash SQL behave
 * correctly (idempotent delete, deadline-gated restore, trash lists deleted rows).
 */
class FileRetentionMapperIntegrationTest extends InfraDbIntegrationTestBase {

    @Autowired private FileAssetMapper fileAssetMapper;
    @Autowired private FileBindingMapper fileBindingMapper;
    @Autowired private ProjectDocumentMapper projectDocumentMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    private static final Instant NOW = Instant.parse("2026-02-20T10:00:00Z");
    private static final Instant PURGE_AFTER = NOW.plus(Duration.ofDays(30));
    private static final Instant EXPIRED_PURGE_AFTER = NOW.minus(Duration.ofDays(1));
    private static final LocalDateTime UPDATED_AT = LocalDateTime.parse("2026-02-20T10:00:00");

    @Test
    void v6AddsLifecycleColumnsToAllThreeTables() {
        for (String table : new String[]{"file_assets", "file_bindings", "project_documents"}) {
            for (String column : new String[]{"deleted_at", "deleted_by", "purge_after", "lifecycle_version"}) {
                Integer count = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM information_schema.columns "
                                + "WHERE table_schema = 'infra' AND table_name = ? AND column_name = ?",
                        Integer.class, table, column);
                assertEquals(1, count, "infra." + table + "." + column + " must exist after V6");
            }
        }
    }

    @Test
    void softDeleteAssetAndBinding_writeLifecycleFieldsAndAreIdempotent() {
        UUID uploaderId = UUID.randomUUID();
        UUID fileId = insertActiveAsset(uploaderId, UUID.randomUUID());
        insertBinding(fileId, FileBindingType.ISSUE_ATTACHMENT, UUID.randomUUID(), uploaderId);

        assertEquals(1, fileAssetMapper.softDeleteById(fileId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT));
        assertEquals(1, fileBindingMapper.softDeleteByFileId(fileId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT));

        // Asset + binding carry the lifecycle fields and the legacy deleted flag is flipped.
        assertEquals(NOW, readInstant("file_assets", "deleted_at", "id", fileId));
        assertEquals(PURGE_AFTER, readInstant("file_assets", "purge_after", "id", fileId));
        assertEquals(uploaderId, readUuid("file_assets", "deleted_by", "id", fileId));
        assertEquals(1L, readLong("file_assets", "lifecycle_version", "id", fileId));
        assertEquals(true, readBool("file_assets", "deleted", "id", fileId));
        assertEquals(1L, readLong("file_bindings", "lifecycle_version", "file_id", fileId));

        // Normal selectById (TableLogic) now excludes the row.
        assertNull(fileAssetMapper.selectById(fileId));

        // Repeat delete is a no-op: 0 rows, purge_after NOT extended.
        assertEquals(0, fileAssetMapper.softDeleteById(fileId, uploaderId,
                NOW.plus(Duration.ofDays(5)), PURGE_AFTER.plus(Duration.ofDays(5)), UPDATED_AT));
        assertEquals(PURGE_AFTER, readInstant("file_assets", "purge_after", "id", fileId));
        assertEquals(1L, readLong("file_assets", "lifecycle_version", "id", fileId));
    }

    @Test
    void restoreAssetAndBinding_clearsFieldsOnlyBeforeDeadline() {
        UUID uploaderId = UUID.randomUUID();
        UUID fileId = insertActiveAsset(uploaderId, UUID.randomUUID());
        insertBinding(fileId, FileBindingType.ISSUE_ATTACHMENT, UUID.randomUUID(), uploaderId);
        fileAssetMapper.softDeleteById(fileId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);
        fileBindingMapper.softDeleteByFileId(fileId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);

        assertEquals(1, fileAssetMapper.restoreById(fileId, NOW, UPDATED_AT));
        assertEquals(1, fileBindingMapper.restoreByFileId(fileId, NOW, UPDATED_AT));

        assertNull(readInstant("file_assets", "deleted_at", "id", fileId));
        assertNull(readInstant("file_assets", "purge_after", "id", fileId));
        assertEquals(2L, readLong("file_assets", "lifecycle_version", "id", fileId));
        assertEquals(false, readBool("file_assets", "deleted", "id", fileId));
        assertNotNull(fileAssetMapper.selectById(fileId));
    }

    @Test
    void restoreReturnsZeroWhenExpired() {
        UUID uploaderId = UUID.randomUUID();
        UUID fileId = insertActiveAsset(uploaderId, UUID.randomUUID());
        // deleted_at two days ago, purge_after one day ago (CHECK: purge_after >= deleted_at).
        fileAssetMapper.softDeleteById(fileId, uploaderId,
                NOW.minus(Duration.ofDays(2)), EXPIRED_PURGE_AFTER, UPDATED_AT);

        assertEquals(0, fileAssetMapper.restoreById(fileId, NOW, UPDATED_AT),
                "restore after the deadline must affect 0 rows");
        assertEquals(true, readBool("file_assets", "deleted", "id", fileId));
    }

    @Test
    void softDeleteAndRestoreDocumentWithAssetAndBinding_shareOneWindow() {
        UUID uploaderId = UUID.randomUUID();
        UUID assetId = insertActiveAsset(uploaderId, UUID.randomUUID());
        UUID documentId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        insertBinding(assetId, FileBindingType.PROJECT_DOCUMENT, projectId, uploaderId);
        insertDocument(documentId, assetId, projectId, uploaderId);

        // Delete: doc + asset + binding all soft-deleted with the same lifecycle window.
        projectDocumentMapper.softDeleteById(documentId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);
        fileAssetMapper.softDeleteById(assetId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);
        fileBindingMapper.softDeleteByFileId(assetId, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);

        assertEquals(1L, readLong("project_documents", "lifecycle_version", "id", documentId));
        assertEquals(1L, readLong("file_assets", "lifecycle_version", "id", assetId));
        assertEquals(1L, readLong("file_bindings", "lifecycle_version", "file_id", assetId));
        assertEquals(NOW, readInstant("project_documents", "deleted_at", "id", documentId));
        assertEquals(PURGE_AFTER, readInstant("file_assets", "purge_after", "id", assetId));

        // Restore: doc + asset + binding all restored (deadline-gated).
        assertEquals(1, projectDocumentMapper.restoreById(documentId, NOW, UPDATED_AT));
        assertEquals(1, fileAssetMapper.restoreById(assetId, NOW, UPDATED_AT));
        assertEquals(1, fileBindingMapper.restoreByFileId(assetId, NOW, UPDATED_AT));
        assertEquals(2L, readLong("project_documents", "lifecycle_version", "id", documentId));
        assertNull(readInstant("project_documents", "deleted_at", "id", documentId));
        assertEquals(false, readBool("project_documents", "deleted", "id", documentId));
    }

    @Test
    void selectTrashByProject_returnsOnlyDeletedAssets() {
        UUID projectId = UUID.randomUUID();
        UUID uploaderId = UUID.randomUUID();
        UUID deleted = insertActiveAsset(uploaderId, projectId);
        insertActiveAsset(uploaderId, projectId); // active, must NOT appear in trash
        fileAssetMapper.softDeleteById(deleted, uploaderId, NOW, PURGE_AFTER, UPDATED_AT);

        Page<FileAssetEntity> page = new Page<>(1, 50);
        var trash = fileAssetMapper.selectTrashByProjectPage(page, projectId, null);

        assertEquals(1, trash.getTotal());
        assertEquals(deleted, trash.getRecords().get(0).getId());
    }

    // --- helpers (UUID throughout) ---

    private UUID insertActiveAsset(UUID uploaderId, UUID projectId) {
        UUID fileId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO file_assets (id, workspace_id, project_id, bucket, object_key, original_filename, "
                        + "content_type, size_bytes, sha256, uploaded_by, category, deleted, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, false, now(), now())",
                fileId, UUID.randomUUID(), projectId, "bucket", "key/" + fileId, "f.txt", "text/plain",
                7L, "sha", uploaderId, "ATTACHMENT");
        return fileId;
    }

    private void insertBinding(UUID fileId, FileBindingType type, UUID targetId, UUID createdBy) {
        jdbcTemplate.update(
                "INSERT INTO file_bindings (id, file_id, target_type, target_id, workspace_id, project_id, "
                        + "created_by, deleted, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, false, now(), now())",
                UUID.randomUUID(), fileId, type.name(), targetId, UUID.randomUUID(), UUID.randomUUID(), createdBy);
    }

    private void insertDocument(UUID documentId, UUID assetId, UUID projectId, UUID uploaderId) {
        jdbcTemplate.update(
                "INSERT INTO project_documents (id, project_id, workspace_id, file_asset_id, title, bucket, "
                        + "object_key, status, created_by, deleted, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'doc', 'bucket', ?, ?, ?, false, now(), now())",
                documentId, projectId, UUID.randomUUID(), assetId, "key/" + documentId,
                ProjectDocumentStatus.PENDING.name(), uploaderId);
    }

    private Instant readInstant(String table, String column, String whereColumn, UUID id) {
        Timestamp ts = jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + whereColumn + " = ?", Timestamp.class, id);
        return ts == null ? null : ts.toInstant();
    }

    private long readLong(String table, String column, String whereColumn, UUID id) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + whereColumn + " = ?", Long.class, id);
    }

    private boolean readBool(String table, String column, String whereColumn, UUID id) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + whereColumn + " = ?", Boolean.class, id);
    }

    private UUID readUuid(String table, String column, String whereColumn, UUID id) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM " + table + " WHERE " + whereColumn + " = ?", UUID.class, id);
    }
}
