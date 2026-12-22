package com.litetask.core.domain.workspace;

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
 * Workspace aggregate root.
 *
 * <p>Recoverable soft-delete lifecycle fields (V6 {@code V6__retention_expand.sql}) mirror
 * {@link com.litetask.core.domain.issue.IssueEntity}: written exclusively by the explicit
 * soft-delete / restore SQL in {@link com.litetask.core.infrastructure.mapper.WorkspaceMapper}
 * ({@code softDeleteById} / {@code restoreById}), never by {@code updateById}, hence
 * {@link FieldStrategy#NEVER} on update. They stay in sync with the legacy boolean {@link #deleted}
 * (Expand-phase dual write) so existing {@code deleted = false} reads and {@code @TableLogic} keep
 * excluding soft-deleted rows until the Contract release.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("workspaces")
public class WorkspaceEntity extends BaseEntity {
    /** Workspace name ({@code NOT NULL}). */
    private String name;
    /** Free-form workspace description, if any. */
    private String description;
    /** UUID of the user who owns the workspace ({@code NOT NULL}). */
    private UUID ownerId;
    /** File id of the workspace icon, if any. */
    private UUID iconFileId;

    /** Legacy soft-delete boolean kept in sync with the retention lifecycle columns. */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** When the row was soft-deleted; {@code NULL} when active. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** UUID of the user who soft-deleted the row; {@code NULL} when active or backfilled. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Physical-purge deadline ({@code deleted_at} + retention period); {@code NULL} when active. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic per-row version bumped on each delete/restore; 0 when never touched. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
