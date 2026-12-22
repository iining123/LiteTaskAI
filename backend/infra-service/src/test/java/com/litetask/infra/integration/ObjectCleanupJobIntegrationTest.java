package com.litetask.infra.integration;

import com.litetask.common.file.ObjectStorageService;
import com.litetask.infra.application.objectcleanup.ObjectCleanupExpiryScanner;
import com.litetask.infra.application.objectcleanup.ObjectCleanupService;
import com.litetask.infra.domain.file.ObjectCleanupTaskEntity;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration test for {@link ObjectCleanupService} / {@link ObjectCleanupMapper} against a real
 * PostgreSQL (Flyway-applied {@code infra} schema) and a real S3-compatible MinIO testcontainer
 * (task card E #8). No mocks for the object store or the database; the S3 {@code deleteObject} and
 * the hard-purge SQL run for real.
 *
 * <p>Skips itself (via {@link Assumptions#assumeTrue}) when the object-cleanup feature did not
 * materialize (MinIO unavailable); the inherited {@code @Testcontainers(disabledWithoutDocker=true)}
 * handles the no-Docker case at the class level.
 */
class ObjectCleanupJobIntegrationTest extends InfraObjectCleanupIntegrationTestBase {

    private static final String BUCKET = "object-cleanup-it";

    @Autowired(required = false) private ObjectCleanupService cleanupService;
    @Autowired(required = false) private ObjectCleanupExpiryScanner expiryScanner;
    @Autowired private ObjectCleanupMapper cleanupMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private ObjectStorageService objectStorageService;
    @Autowired private PlatformTransactionManager transactionManager;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        // Isolate from other tests sharing this Postgres singleton: remove only this test bucket's rows
        // (other tests / classes use different buckets). Children (bindings) before assets.
        jdbcTemplate.update("DELETE FROM object_cleanup_tasks WHERE bucket = ?", BUCKET);
        jdbcTemplate.update("DELETE FROM file_bindings WHERE file_id IN "
                + "(SELECT id FROM file_assets WHERE bucket = ?)", BUCKET);
        jdbcTemplate.update("DELETE FROM project_documents WHERE bucket = ?", BUCKET);
        jdbcTemplate.update("DELETE FROM file_assets WHERE bucket = ?", BUCKET);

        Assumptions.assumeTrue(cleanupService != null, "object cleanup disabled (MinIO unavailable)");
        objectStorageService.createBucket(BUCKET);
        executor = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    // ---- end-to-end success (#3, #5) ----------------------------------------------

    @Test
    void endToEnd_objectDeletedAndMetadataPurged() {
        String key = uniqueKey();
        UUID fileId = insertSoftDeletedAsset(BUCKET, key, expiredDeletedAt(), expiredPurgeAfter());
        insertSoftDeletedBinding(fileId);
        UUID taskId = insertTask(BUCKET, key, "PENDING", 0, null, null);
        seedObject(BUCKET, key);

        int processed = cleanupService.processBatch();

        assertEquals(1, processed);
        assertFalse(objectStorageService.objectExists(BUCKET, key), "S3 object must be deleted");
        assertEquals(0, countRows("file_assets", fileId), "asset metadata must be hard-purged");
        assertEquals(0, countRows("file_bindings", "file_id", fileId), "binding metadata must be hard-purged");
        assertEquals("COMPLETED", taskStatus(taskId));
    }

    @Test
    void missingObject_treatedAsSuccess() {
        // Object is never uploaded (already gone / never existed): delete must still succeed.
        String key = uniqueKey();
        UUID fileId = insertSoftDeletedAsset(BUCKET, key, expiredDeletedAt(), expiredPurgeAfter());
        insertSoftDeletedBinding(fileId);
        UUID taskId = insertTask(BUCKET, key, "PENDING", 0, null, null);
        // no seedObject

        cleanupService.processBatch();

        assertEquals("COMPLETED", taskStatus(taskId));
        assertEquals(0, countRows("file_assets", fileId));
    }

    // ---- active-binding guard (#4) ------------------------------------------------

    @Test
    void activeBinding_blocksDeletionAndMarksConflict() {
        String key = uniqueKey();
        UUID fileId = insertActiveAsset(BUCKET, key);
        insertActiveBinding(fileId); // ACTIVE binding -> object still referenced
        UUID taskId = insertTask(BUCKET, key, "PENDING", 0, null, null);
        seedObject(BUCKET, key);

        cleanupService.processBatch();

        assertEquals("CONFLICT", taskStatus(taskId));
        assertTrue(objectStorageService.objectExists(BUCKET, key), "object must NOT be deleted while referenced");
        assertEquals(1, countRows("file_assets", fileId), "active asset metadata must NOT be purged");
    }

    // ---- lease recovery + FAILED reclaim (#2) ------------------------------------

    @Test
    void leaseRecovery_reclaimsExpiredLease() {
        String key = uniqueKey();
        UUID fileId = insertSoftDeletedAsset(BUCKET, key, expiredDeletedAt(), expiredPurgeAfter());
        insertSoftDeletedBinding(fileId);
        // PROCESSING with a lease that already expired -> reclaimable.
        UUID taskId = insertTask(BUCKET, key, "PROCESSING", 0, null, Instant.now().minus(Duration.ofSeconds(5)));
        seedObject(BUCKET, key);

        cleanupService.processBatch();

        assertEquals("COMPLETED", taskStatus(taskId), "an expired-lease PROCESSING task must be reclaimed");
        assertFalse(objectStorageService.objectExists(BUCKET, key));
    }

    @Test
    void failedTaskReclaimedAndRetriedToCompletion() {
        String key = uniqueKey();
        UUID fileId = insertSoftDeletedAsset(BUCKET, key, expiredDeletedAt(), expiredPurgeAfter());
        insertSoftDeletedBinding(fileId);
        // FAILED with a past next_retry_at (due) and a prior failure already counted.
        UUID taskId = insertTask(BUCKET, key, "FAILED", 1, Instant.now().minus(Duration.ofSeconds(5)), null);
        seedObject(BUCKET, key);

        cleanupService.processBatch();

        assertEquals("COMPLETED", taskStatus(taskId), "a due FAILED task must be reclaimed and retried");
        assertEquals(0, countRows("file_assets", fileId));
    }

    @Test
    void deadAndCompleted_areNotReclaimed() {
        String key1 = uniqueKey();
        UUID deadTask = insertTask(BUCKET, key1, "DEAD", 99, null, null);
        String key2 = uniqueKey();
        UUID completedTask = insertTask(BUCKET, key2, "COMPLETED", 0, null, null);
        seedObject(BUCKET, key1);
        seedObject(BUCKET, key2);

        cleanupService.processBatch();

        assertEquals("DEAD", taskStatus(deadTask), "DEAD is terminal");
        assertEquals("COMPLETED", taskStatus(completedTask), "COMPLETED is terminal");
        assertTrue(objectStorageService.objectExists(BUCKET, key1), "DEAD task must not delete its object");
        assertTrue(objectStorageService.objectExists(BUCKET, key2), "COMPLETED task must not re-run");
    }

    // ---- dedup (#6) ---------------------------------------------------------------

    @Test
    void enqueue_dedupByBucketAndObjectKey() {
        String key = uniqueKey();
        boolean first = cleanupService.enqueue(null, BUCKET, key, "FILE_EXPIRED");
        boolean second = cleanupService.enqueue(null, BUCKET, key, "FILE_EXPIRED");

        assertTrue(first);
        assertFalse(second, "second enqueue for the same (bucket, object_key) is deduped");
        assertEquals(1, countTasksByObject(BUCKET, key), "exactly one task per (bucket, object_key)");
    }

    // ---- expiry scanner: independent-delete enqueue (blocking issue #1) -------------

    /**
     * A file/document deleted on its own is not under a purged parent, so no purge event enqueues a
     * cleanup task for it. The expiry scanner closes that gap: it enqueues a task for soft-deleted
     * assets whose purge_after has elapsed, but NOT for assets still inside the 30-day window
     * (enqueueing early would let the cleanup job delete the object before restore is possible), and
     * NOT for assets that already have a task. The enqueued task is then drained by the cleanup job.
     */
    @Test
    void expiryScanner_enqueuesOnlyExpiredUnenqueuedAssets_thenCleanupDrains() {
        Assumptions.assumeTrue(expiryScanner != null, "expiry scanner disabled (MinIO unavailable)");

        // 1. Expired + NOT yet enqueued -> scanner must create exactly one task for this asset.
        String expiredKey = uniqueKey();
        UUID expiredFileId = insertSoftDeletedAsset(BUCKET, expiredKey, expiredDeletedAt(), expiredPurgeAfter());
        insertSoftDeletedBinding(expiredFileId);
        seedObject(BUCKET, expiredKey);

        // 2. Soft-deleted but purge_after is in the FUTURE (still inside the 30-day window) -> must
        //    NOT be enqueued; the object must survive until the window elapses.
        String futureKey = uniqueKey();
        insertSoftDeletedAsset(BUCKET, futureKey,
                Instant.now().minus(Duration.ofDays(1)), Instant.now().plus(Duration.ofDays(29)));

        // 3. Expired but ALREADY has a (terminal) task -> scanner must not create a duplicate.
        String alreadyEnqueuedKey = uniqueKey();
        insertSoftDeletedAsset(BUCKET, alreadyEnqueuedKey, expiredDeletedAt(), expiredPurgeAfter());
        insertTask(BUCKET, alreadyEnqueuedKey, "COMPLETED", 0, null, null);

        expiryScanner.scanExpiredAssets();

        assertEquals(1, countTasksByObject(BUCKET, expiredKey), "expired unenqueued asset must get a task");
        assertEquals(0, countTasksByObject(BUCKET, futureKey), "future-purge asset must NOT be enqueued early");
        assertEquals(1, countTasksByObject(BUCKET, alreadyEnqueuedKey), "already-enqueued asset must not get a duplicate");

        // The newly-enqueued task is now drainable: processBatch deletes the object + purges metadata.
        cleanupService.processBatch();

        assertEquals("COMPLETED", taskStatusForObject(BUCKET, expiredKey),
                "the scanner-enqueued task must be processed to completion");
        assertFalse(objectStorageService.objectExists(BUCKET, expiredKey), "expired asset object must be cleaned up");
        assertEquals(0, countRows("file_assets", expiredFileId), "expired asset metadata must be hard-purged");
    }

    // ---- multi-instance SKIP LOCKED (#2) -----------------------------------------

    @Test
    void skipLocked_concurrentClaimsDoNotOverlap() throws Exception {
        // 6 PENDING tasks; two transactions each claim 3 with FOR UPDATE SKIP LOCKED while the other
        // still holds its locks -> the two claimed sets must be disjoint (no double-claim).
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            all.add(insertTask(BUCKET, "skip/" + i, "PENDING", 0, null, null));
        }
        Instant now = Instant.now();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch aClaimed = new CountDownLatch(1);
        CountDownLatch aRelease = new CountDownLatch(1);

        Future<List<UUID>> a = executor.submit(() -> tx.execute(status -> {
            List<UUID> claimed = cleanupMapper.selectClaimableForUpdate(now, 3).stream()
                    .map(ObjectCleanupTaskEntity::getId).toList();
            aClaimed.countDown();
            try {
                aRelease.await(15, TimeUnit.SECONDS); // hold the row locks until B has queried
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return claimed;
        }));
        Future<List<UUID>> b = executor.submit(() -> tx.execute(status -> {
            try {
                aClaimed.await(15, TimeUnit.SECONDS); // wait until A holds locks
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            List<UUID> claimed = cleanupMapper.selectClaimableForUpdate(now, 3).stream()
                    .map(ObjectCleanupTaskEntity::getId).toList();
            aRelease.countDown();
            return claimed;
        }));

        List<UUID> claimedA = a.get(30, TimeUnit.SECONDS);
        List<UUID> claimedB = b.get(30, TimeUnit.SECONDS);

        assertEquals(3, claimedA.size());
        assertEquals(3, claimedB.size());
        assertTrue(Collections.disjoint(claimedA, claimedB), "two instances must never claim the same row");
        assertNotEquals(claimedA, claimedB);
    }

    // ---- helpers ------------------------------------------------------------------

    private void seedObject(String bucket, String key) {
        byte[] content = "hello-cleanup".getBytes();
        objectStorageService.putObject(bucket, key, new ByteArrayInputStream(content), content.length, "text/plain");
        assertTrue(objectStorageService.objectExists(bucket, key), "seed object must be present before cleanup");
    }

    private static String uniqueKey() {
        return "it/" + UUID.randomUUID() + "/f.txt";
    }

    private static Instant expiredDeletedAt() {
        return Instant.now().minus(Duration.ofDays(31));
    }

    private static Instant expiredPurgeAfter() {
        return Instant.now().minus(Duration.ofDays(1)); // >= deleted_at, <= now (expired)
    }

    private UUID insertSoftDeletedAsset(String bucket, String objectKey, Instant deletedAt, Instant purgeAfter) {
        UUID fileId = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                "INSERT INTO file_assets (id, workspace_id, project_id, bucket, object_key, original_filename, "
                        + "content_type, size_bytes, sha256, uploaded_by, category, deleted, deleted_at, purge_after, "
                        + "lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'f.txt', 'text/plain', 4, 'sha', ?, 'ATTACHMENT', true, ?, ?, 1, ?, ?)",
                fileId, UUID.randomUUID(), UUID.randomUUID(), bucket, objectKey, UUID.randomUUID(),
                Timestamp.from(deletedAt), Timestamp.from(purgeAfter), now, now);
        return fileId;
    }

    private UUID insertActiveAsset(String bucket, String objectKey) {
        UUID fileId = UUID.randomUUID();
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                "INSERT INTO file_assets (id, workspace_id, project_id, bucket, object_key, original_filename, "
                        + "content_type, size_bytes, sha256, uploaded_by, category, deleted, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'f.txt', 'text/plain', 4, 'sha', ?, 'ATTACHMENT', false, ?, ?)",
                fileId, UUID.randomUUID(), UUID.randomUUID(), bucket, objectKey, UUID.randomUUID(), now, now);
        return fileId;
    }

    private void insertSoftDeletedBinding(UUID fileId) {
        insertBinding(fileId, true, expiredDeletedAt(), expiredPurgeAfter());
    }

    private void insertActiveBinding(UUID fileId) {
        insertBinding(fileId, false, null, null);
    }

    private void insertBinding(UUID fileId, boolean deleted, Instant deletedAt, Instant purgeAfter) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update(
                "INSERT INTO file_bindings (id, file_id, target_type, target_id, workspace_id, project_id, "
                        + "created_by, deleted, deleted_at, purge_after, lifecycle_version, created_at, updated_at) "
                        + "VALUES (?, ?, 'ISSUE_ATTACHMENT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                UUID.randomUUID(), fileId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                deleted,
                deletedAt == null ? null : Timestamp.from(deletedAt),
                purgeAfter == null ? null : Timestamp.from(purgeAfter),
                deleted ? 1 : 0, now, now);
    }

    private UUID insertTask(String bucket, String objectKey, String status, int retryCount,
                            Instant nextRetryAt, Instant leaseUntil) {
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO object_cleanup_tasks (id, file_id, bucket, object_key, reason, status, retry_count, "
                        + "next_retry_at, lease_until, created_at, updated_at) "
                        + "VALUES (?, NULL, ?, ?, 'FILE_EXPIRED', ?, ?, ?, ?, now(), now())",
                taskId, bucket, objectKey, status, retryCount,
                nextRetryAt == null ? null : Timestamp.from(nextRetryAt),
                leaseUntil == null ? null : Timestamp.from(leaseUntil));
        return taskId;
    }

    private String taskStatus(UUID taskId) {
        ObjectCleanupTaskEntity task = cleanupMapper.selectById(taskId);
        assertNotNull(task, "task must still exist");
        return task.getStatus();
    }

    private int countRows(String table, UUID id) {
        return countRows(table, "id", id);
    }

    private int countRows(String table, String idColumn, UUID id) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + idColumn + " = ?", Integer.class, id);
        return count == null ? 0 : count;
    }

    private int countTasksByObject(String bucket, String objectKey) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM object_cleanup_tasks WHERE bucket = ? AND object_key = ?",
                Integer.class, bucket, objectKey);
        return count == null ? 0 : count;
    }

    private String taskStatusForObject(String bucket, String objectKey) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM object_cleanup_tasks WHERE bucket = ? AND object_key = ?",
                String.class, bucket, objectKey);
    }
}
