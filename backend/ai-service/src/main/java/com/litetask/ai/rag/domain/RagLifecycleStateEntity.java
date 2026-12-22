package com.litetask.ai.rag.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code rag.resource_lifecycle_state} (V4): the latest delete/restore/purge lifecycle
 * state ai-service has applied for a business resource.
 *
 * <p>Composite key {@code (resourceType, resourceId)} - like {@link RagConsumedEventEntity} this has
 * no single {@code @TableId}; all access is via explicit SQL in {@link RagLifecycleStateMapper}, so
 * MyBatis-Plus built-in {@code selectById} is not used.
 *
 * <p>{@code updatedAt} is {@link Instant} (the column is {@code TIMESTAMPTZ}); pgjdbc cannot map
 * {@code TIMESTAMPTZ} to {@code LocalDateTime}, so this intentionally does NOT extend
 * {@code BaseEntity} (whose audit columns are timezone-less {@code LocalDateTime}).
 */
@Data
@ToString
@TableName("rag.resource_lifecycle_state")
public class RagLifecycleStateEntity {
    /** ISSUE / PROJECT / WORKSPACE (upper-cased from the lifecycle payload's resourceType). */
    private String resourceType;
    /** Business resource id; half of the composite key {@code (resourceType, resourceId)}. */
    private UUID resourceId;
    /** Workspace scope of the resource, cached for scope checks. */
    private UUID workspaceId;
    /** Project scope of the resource, cached for scope checks. */
    private UUID projectId;
    /** Monotonic version from the lifecycle event; only strictly newer versions apply. */
    private long lifecycleVersion;
    /** ACTIVE / DELETED / PURGED. */
    private String state;
    /** Timestamp (TIMESTAMPTZ) of the last applied lifecycle state. */
    private Instant updatedAt;
}
