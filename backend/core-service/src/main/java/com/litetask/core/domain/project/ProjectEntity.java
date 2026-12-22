package com.litetask.core.domain.project;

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
 * Project aggregate root.
 *
 * <p>Recoverable soft-delete lifecycle fields (V6 {@code V6__retention_expand.sql}) mirror
 * {@link com.litetask.core.domain.issue.IssueEntity}: written exclusively by the explicit
 * soft-delete / restore SQL in {@link com.litetask.core.infrastructure.mapper.ProjectMapper}
 * ({@code softDeleteById} / {@code restoreById}), never by {@code updateById}, hence
 * {@link FieldStrategy#NEVER} on update. They stay in sync with the legacy boolean {@link #deleted}
 * (Expand-phase dual write) so existing {@code deleted = false} reads and {@code @TableLogic} keep
 * excluding soft-deleted rows until the Contract release.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("projects")
public class ProjectEntity extends BaseEntity {
    /** Workspace the project belongs to. */
    private UUID workspaceId;
    /** Project name. */
    private String name;
    /** Short unique identifier for the project. */
    private String identifier;
    /** Project description. */
    private String description;
    /** Project status. */
    private String status;
    /** Icon file reference (infra-service file id), if set. */
    private UUID iconFileId;
    /** Monotonic counter used to assign sequential issue numbers. */
    private Integer issueNumberCounter;

    /** Legacy boolean soft-delete flag, dual-written with the lifecycle columns (see class doc). */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** Timestamp the project was soft-deleted, or null while active (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** User who soft-deleted the project, or null while active (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Cutoff after which the soft-deleted project can be purged (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic version bumped on every delete/restore (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
