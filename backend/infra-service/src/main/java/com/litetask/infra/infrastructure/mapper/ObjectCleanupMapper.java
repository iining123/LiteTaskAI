package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.file.ObjectCleanupTaskEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * All SQL for the durable object-cleanup task queue (V7 {@code infra.object_cleanup_tasks}, plan §4.7
 * / §9.5, task card E).
 *
 * <p>Every write is an explicit, conditional single statement - never MyBatis-Plus {@code insert} /
 * {@code updateById} - so the dedup ({@code ON CONFLICT DO NOTHING}) and the claim
 * ({@code FOR UPDATE SKIP LOCKED}) and the status transitions are exactly as written and are not
 * touched by auto-fill or optimistic-lock plugins.
 *
 * <p>The claim ({@link #selectClaimableForUpdate}) and the physical-metadata purge
 * ({@link #deleteDocumentsByObject} / {@link #deleteBindingsByObject} / {@link #deleteAssetsByObject}
 * + {@link #markCompleted}) are each invoked from a {@code @Transactional} method in
 * {@link com.litetask.infra.application.objectcleanup.ObjectCleanupTransactionService}, so the
 * {@code FOR UPDATE} row lock is held across the claim+markProcessing, and the three hard deletes +
 * markCompleted commit atomically. The S3 {@code deleteObject} call happens BETWEEN those two
 * transactions (never inside one) so a slow / hung object store cannot hold business-row locks
 * (task card E #3).
 */
@Mapper
public interface ObjectCleanupMapper extends BaseMapper<ObjectCleanupTaskEntity> {

    // ---- enqueue (dedup) -----------------------------------------------------------

    /**
     * Inserts a PENDING task, no-op if (bucket, object_key) already exists. The unique index
     * {@code uniq_object_cleanup_object} provides database-level dedup so duplicate purge events
     * never create duplicate work (task card E #6). Returns 1 if inserted, 0 if deduped.
     */
    @Insert("INSERT INTO object_cleanup_tasks "
            + "(id, file_id, bucket, object_key, reason, status, retry_count, "
            + "next_retry_at, lease_until, last_error, completed_at, created_at, updated_at) "
            + "VALUES (#{id}, #{fileId}, #{bucket}, #{objectKey}, #{reason}, 'PENDING', 0, "
            + "NULL, NULL, NULL, NULL, #{now}, #{now}) "
            + "ON CONFLICT (bucket, object_key) DO NOTHING")
    int insertIgnoreOnConflict(@Param("id") UUID id,
                               @Param("fileId") UUID fileId,
                               @Param("bucket") String bucket,
                               @Param("objectKey") String objectKey,
                               @Param("reason") String reason,
                               @Param("now") Instant now);

    // ---- claim (multi-instance + lease recovery) ----------------------------------

    /**
     * Claims up to {@code limit} due tasks, locking them {@code FOR UPDATE SKIP LOCKED} so concurrent
     * instances never claim the same row (task card E #2). Claimable:
     * <ul>
     *   <li>PENDING / FAILED whose backoff has elapsed ({@code next_retry_at IS NULL OR <= now});</li>
     *   <li>PROCESSING whose lease has expired ({@code lease_until <= now}) - lease-timeout recovery
     *       for an instance that died mid-processing.</li>
     * </ul>
     * {@code NULLS FIRST} makes never-retried PENDING rows (next_retry_at NULL) come first, then by
     * {@code created_at} (oldest first). Must be called inside a transaction together with
     * {@link #markProcessing} so the row lock spans both.
     */
    @Select("SELECT * FROM object_cleanup_tasks "
            + "WHERE (status IN ('PENDING','FAILED') AND (next_retry_at IS NULL OR next_retry_at <= #{now})) "
            + "OR (status = 'PROCESSING' AND lease_until <= #{now}) "
            + "ORDER BY next_retry_at NULLS FIRST, created_at "
            + "LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<ObjectCleanupTaskEntity> selectClaimableForUpdate(@Param("now") Instant now,
                                                            @Param("limit") int limit);

    /** Marks a claimed task PROCESSING and stamps its lease. Called inside the claim transaction. */
    @Update("UPDATE object_cleanup_tasks SET status = 'PROCESSING', lease_until = #{leaseUntil}, "
            + "updated_at = #{now} WHERE id = #{id}")
    int markProcessing(@Param("id") UUID id,
                       @Param("leaseUntil") Instant leaseUntil,
                       @Param("now") Instant now);

    // ---- active-binding guard (task card E #4) -------------------------------------

    /**
     * Count of ACTIVE file_bindings (deleted_at IS NULL) on any file_asset with this bucket+object_key.
     * If &gt; 0 the object is still referenced by live business data and MUST NOT be deleted - the task
     * goes to CONFLICT and alerts. Defends against a future file-reuse feature sharing one object
     * across bindings (plan §9.5); today one asset maps to one object, so this is &gt; 0 only on a race
     * or invariant violation.
     */
    @Select("SELECT count(*) FROM file_bindings b "
            + "JOIN file_assets a ON b.file_id = a.id "
            + "WHERE a.bucket = #{bucket} AND a.object_key = #{objectKey} AND b.deleted_at IS NULL")
    int countActiveBindingsByObject(@Param("bucket") String bucket,
                                    @Param("objectKey") String objectKey);

    // ---- success: hard-purge metadata + COMPLETED (task card E #5) -----------------
    // Order: project_documents -> file_bindings -> file_assets (children reference file_assets.id).
    // All gated on deleted_at IS NOT NULL so an active row is never hard-deleted even if the
    // active-binding check raced; the conflict check already guarantees none are active for this object.

    /** Marks a claimed task COMPLETED, clearing its lease, retry and error fields. */
    @Update("UPDATE object_cleanup_tasks SET status = 'COMPLETED', completed_at = #{now}, "
            + "last_error = NULL, lease_until = NULL, next_retry_at = NULL, updated_at = #{now} "
            + "WHERE id = #{id}")
    int markCompleted(@Param("id") UUID id, @Param("now") Instant now);

    /** Hard-deletes soft-deleted project_documents rows whose S3 object matches (gated on deleted_at IS NOT NULL). */
    @Delete("DELETE FROM project_documents WHERE bucket = #{bucket} AND object_key = #{objectKey} "
            + "AND deleted_at IS NOT NULL")
    int deleteDocumentsByObject(@Param("bucket") String bucket, @Param("objectKey") String objectKey);

    /** Hard-deletes soft-deleted file_bindings rows whose file asset matches the S3 object (gated on deleted_at IS NOT NULL). */
    @Delete("DELETE FROM file_bindings WHERE deleted_at IS NOT NULL "
            + "AND file_id IN (SELECT id FROM file_assets WHERE bucket = #{bucket} AND object_key = #{objectKey})")
    int deleteBindingsByObject(@Param("bucket") String bucket, @Param("objectKey") String objectKey);

    /** Hard-deletes soft-deleted file_assets rows whose S3 object matches (gated on deleted_at IS NOT NULL). */
    @Delete("DELETE FROM file_assets WHERE bucket = #{bucket} "
            + "AND object_key = #{objectKey} AND deleted_at IS NOT NULL")
    int deleteAssetsByObject(@Param("bucket") String bucket, @Param("objectKey") String objectKey);

    // ---- failure / conflict transitions --------------------------------------------

    /**
     * Records a failed delete attempt: retry_count + 1, next_retry_at = backoff, last_error = redacted
     * summary. {@code newStatus} is FAILED (retryable) or DEAD (max retries exhausted); for DEAD,
     * {@code nextRetryAt} is null (terminal, never re-claimed).
     */
    @Update("UPDATE object_cleanup_tasks SET status = #{newStatus}, retry_count = retry_count + 1, "
            + "next_retry_at = #{nextRetryAt}, last_error = #{lastError}, lease_until = NULL, "
            + "updated_at = #{now} WHERE id = #{id}")
    int markFailed(@Param("id") UUID id,
                   @Param("newStatus") String newStatus,
                   @Param("nextRetryAt") Instant nextRetryAt,
                   @Param("lastError") String lastError,
                   @Param("now") Instant now);

    /** Terminal CONFLICT: an active binding forbids deletion. next_retry_at NULL (never auto-reclaimed). */
    @Update("UPDATE object_cleanup_tasks SET status = 'CONFLICT', last_error = #{reason}, "
            + "lease_until = NULL, next_retry_at = NULL, updated_at = #{now} WHERE id = #{id}")
    int markConflict(@Param("id") UUID id,
                     @Param("reason") String reason,
                     @Param("now") Instant now);

    // ---- backlog / observability ---------------------------------------------------

    /** Count of tasks in a given status (backlog + test assertions). */
    @Select("SELECT count(*) FROM object_cleanup_tasks WHERE status = #{status}")
    int countByStatus(@Param("status") String status);
}
