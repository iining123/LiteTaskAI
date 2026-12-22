package com.litetask.core.domain.issue;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * Issue workflow state (project-scoped).
 *
 * <p>Unlike the boolean-{@code deleted} aggregates (Issue/Workspace/Project/Comment),
 * {@code issue_states} has no legacy {@code deleted} boolean column - it was hard-deleted before
 * retention. V6 added only the four lifecycle columns, so the active filter is {@code deleted_at IS
 * NULL} directly: {@link TableLogic} is applied to {@link #deletedAt} with {@code value="NULL"} /
 * {@code delval="now()"}, which makes MyBatis-Plus auto-append {@code deleted_at IS NULL} to
 * {@code selectById}/{@code selectList}/{@code selectCount}. The soft delete itself is written by
 * the explicit SQL in {@link com.litetask.core.infrastructure.mapper.IssueStateMapper}
 * ({@code softDeleteById} / {@code restoreById}), never by {@code updateById}.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_states")
public class IssueStateEntity extends BaseEntity {
    /** Project the state belongs to. */
    private UUID projectId;
    /** State name. */
    private String name;
    /** Category grouping the state within the workflow. */
    private String category;
    /** Display color for the state. */
    private String color;
    /** Ordering of the state within the workflow. */
    private Integer sortOrder;
    /** Whether this is the project's default state. */
    private Boolean isDefault;

    /** Soft-delete timestamp; {@code @TableLogic} active filter (see class doc). */
    @TableLogic(value = "NULL", delval = "now()")
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** User who soft-deleted the state, or null while active. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Cutoff after which the soft-deleted state can be purged. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic version bumped on every delete/restore. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
