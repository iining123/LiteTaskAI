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
import java.time.LocalDate;
import java.util.UUID;

/**
 * Recoverable soft-delete lifecycle fields (V6 {@code V6__retention_expand.sql}).
 *
 * <p>These are written exclusively by the explicit soft-delete / restore SQL in
 * {@link com.litetask.core.infrastructure.mapper.IssueMapper} ({@code softDeleteById} /
 * {@code restoreById}), never by {@code updateById} - hence
 * {@link FieldStrategy#NEVER} on update. They stay in sync with the legacy boolean {@link #deleted}
 * flag (Expand-phase dual write): a soft delete sets both {@code deleted = true} and
 * {@code deleted_at / deleted_by / purge_after}, so existing {@code deleted = false} reads and
 * {@code @TableLogic} keep excluding soft-deleted rows until the Contract release.
 *
 * <p>{@code deleted_at} / {@code purge_after} are {@code TIMESTAMPTZ} (timezone-stable, so the
 * purge deadline comparison is correct regardless of session timezone); the Java type is
 * {@link Instant}. {@code lifecycle_version} is bumped on every delete / restore and carried in
 * lifecycle outbox events so consumers can reject out-of-order events.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issues")
public class IssueEntity extends BaseEntity {
    /** Workspace the issue belongs to. */
    private UUID workspaceId;
    /** Project the issue belongs to. */
    private UUID projectId;
    /** Sequential issue number within the project. */
    private Integer number;
    /** Issue title. */
    private String title;
    /** Issue description. */
    private String description;
    /** Workflow state of the issue ({@code issue_states} row id). */
    private UUID stateId;
    /** Issue priority. */
    private String priority;
    /** Planned start date. */
    private LocalDate startDate;
    /** Due date. */
    private LocalDate dueDate;
    /** User who created the issue. */
    private UUID createdBy;

    /**
     * Denormalized attachment counter, kept in sync by consuming
     * {@code file.issue_attachment.created/deleted} from infra-service
     * (see {@code CoreIssueAttachmentCountWorker}). Read from the row on select; never written by
     * {@code updateById} (updateStrategy = NEVER) so a concurrent counter event is not clobbered by
     * an issue edit that re-persists a stale value — the only writes are the atomic +1/-1 SQL in
     * {@link com.litetask.core.infrastructure.mapper.IssueMapper}.
     */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private int attachmentCount;

    /** Legacy boolean soft-delete flag, dual-written with the lifecycle columns (see class doc). */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** Timestamp the issue was soft-deleted, or null while active (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** User who soft-deleted the issue, or null while active (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Cutoff after which the soft-deleted issue can be purged (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic version bumped on every delete/restore (see class doc). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
