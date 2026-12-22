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
 * Issue label (project-scoped).
 *
 * <p>Same lifecycle strategy as {@link IssueStateEntity}: {@code issue_labels} has no legacy
 * {@code deleted} boolean (hard-deleted before retention), so {@link TableLogic} is applied to
 * {@link #deletedAt} with {@code value="NULL"}. The soft delete is written by the explicit SQL in
 * {@link com.litetask.core.infrastructure.mapper.IssueLabelMapper}.
 *
 * <p>{@code issue_labels} has a UNIQUE index on {@code (project_id, name)} that covers ALL rows
 * (including soft-deleted), so a soft-deleted label's name stays reserved for the 30-day restore
 * window (plan §2.5). The create/rename duplicate check therefore uses a raw count that includes
 * soft-deleted rows, to surface a clean 409 instead of a DB unique-violation 500.
 *
 * <p>On soft delete the {@code issue_label_relations} rows are KEPT (not deleted): the label is
 * hidden on issues via the {@code deleted_at IS NULL} filter, and restore re-shows it on its
 * original issues. Relations are physically removed only when the label is purged (later increment).
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_labels")
public class IssueLabelEntity extends BaseEntity {
    /** Project the label belongs to. */
    private UUID projectId;
    /** Label name; unique per project (see class doc). */
    private String name;
    /** Display color for the label. */
    private String color;

    /** Soft-delete timestamp; {@code @TableLogic} active filter (see class doc). */
    @TableLogic(value = "NULL", delval = "now()")
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** User who soft-deleted the label, or null while active. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Cutoff after which the soft-deleted label can be purged. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic version bumped on every delete/restore. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
