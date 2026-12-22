package com.litetask.core.domain.comment;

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
 * Issue comment aggregate.
 *
 * <p>Recoverable soft-delete lifecycle fields (V6 {@code V6__retention_expand.sql}) mirror
 * {@link com.litetask.core.domain.issue.IssueEntity}: written exclusively by the explicit
 * soft-delete / restore SQL in {@link com.litetask.core.infrastructure.mapper.IssueCommentMapper},
 * never by {@code updateById}, hence {@link FieldStrategy#NEVER} on update. They stay in sync with
 * the legacy boolean {@link #deleted} (Expand-phase dual write).
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("issue_comments")
public class IssueCommentEntity extends BaseEntity {
    /** ID of the workspace the comment belongs to. */
    private UUID workspaceId;
    /** ID of the project the comment belongs to. */
    private UUID projectId;
    /** ID of the issue the comment is attached to. */
    private UUID issueId;
    /** The comment body text. */
    private String content;
    /** ID of the user who created the comment. */
    private UUID createdBy;
    /** ID of the user who last updated the comment. */
    private UUID updatedBy;

    /** Logical-delete flag: {@code false} = active, {@code true} = soft-deleted (MyBatis-Plus {@code @TableLogic}). */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** Instant the comment was soft-deleted; written only by the explicit soft-delete/restore SQL, never via {@code updateById}. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** ID of the user who soft-deleted the comment; written only by the explicit soft-delete/restore SQL. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Instant after which the soft-deleted comment becomes eligible for hard purge. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Monotonic lifecycle version maintained by the soft-delete/restore SQL, kept in sync with {@link #deleted}. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
