package com.litetask.infra.domain.file;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code infra.object_cleanup_tasks} (V7): a durable, deduplicated instruction to delete
 * one S3 object (bucket, object_key) after its 30-day restore window, then hard-purge the matching
 * file_assets / file_bindings / project_documents metadata.
 *
 * <p>ALL writes go through explicit SQL in {@link com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper}
 * (insertIgnoreOnConflict / markProcessing / markCompleted / markFailed / markConflict) - never through
 * MyBatis-Plus {@code insert/updateById}. That is deliberate: the claim uses
 * {@code FOR UPDATE SKIP LOCKED}, the dedup uses {@code ON CONFLICT DO NOTHING}, and the status
 * transitions are conditional single-statement updates that must not be touched by auto-fill.
 *
 * <p>Does NOT extend {@code BaseEntity}: every timestamp column in this table is {@code TIMESTAMPTZ}
 * (plan §4.7 - the lease / backoff / retry comparisons must be timezone-stable), and the legacy
 * {@code BaseEntity} audit columns are timezone-less {@code LocalDateTime}, which pgjdbc cannot map
 * from a {@code TIMESTAMPTZ} column. Using {@link Instant} throughout keeps the entity and the table
 * consistent and avoids that conversion failure. The audit timestamps are set explicitly in the raw
 * SQL (not by {@code AuditMetaObjectHandler}, which only fires for MyBatis-Plus built-in methods).
 *
 * <p>{@link #status} is a String (not the enum) so raw-SQL result mapping is unambiguous; the valid
 * values are enumerated in {@link ObjectCleanupTaskStatus}.
 */
@Data
@ToString
@TableName("object_cleanup_tasks")
public class ObjectCleanupTaskEntity {

    /** Primary key (client-supplied). */
    @TableId(type = IdType.INPUT)
    private UUID id;

    /** The file_assets.id this task was enqueued for; nullable (a parent purge event may only know bucket+key). */
    private UUID fileId;
    /** Object-storage bucket containing the object to delete. */
    private String bucket;
    /** Object-storage key of the object to delete. */
    private String objectKey;
    /** Why the object should be cleaned up, e.g. FILE_EXPIRED / ISSUE_PURGED (free-form, {@code VARCHAR(64)}). */
    private String reason;
    /** See {@link ObjectCleanupTaskStatus}. */
    private String status;
    /** Number of failed delete attempts so far. */
    private int retryCount;
    /** NULL = immediately due (PENDING); set on FAILED for exponential backoff. */
    private Instant nextRetryAt;
    /** Set when PROCESSING; the task is reclaimable once {@code lease_until <= now}. */
    private Instant leaseUntil;
    /** Redacted, credential-free error summary ({@code VARCHAR(1000)}). */
    private String lastError;
    /** When the task reached a terminal state. */
    private Instant completedAt;
    /** When the task was enqueued. */
    private Instant createdAt;
    /** When the task row was last updated. */
    private Instant updatedAt;
}
