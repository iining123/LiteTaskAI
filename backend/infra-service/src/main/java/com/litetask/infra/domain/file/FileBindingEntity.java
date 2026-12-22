package com.litetask.infra.domain.file;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.Instant;
import java.util.UUID;

/**
 * Recoverable soft-delete lifecycle fields (V6). Written by the explicit {@code softDeleteByFileId} /
 * {@code restoreByFileId} SQL in {@link com.litetask.infra.infrastructure.mapper.FileBindingMapper},
 * in the SAME transaction as the {@link FileAssetEntity} lifecycle write, so an asset and its
 * binding(s) are always restored together. See {@link FileAssetEntity} for the dual-write rationale.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("file_bindings")
public class FileBindingEntity extends BaseEntity {
    /** ID of the bound {@link FileAssetEntity}. */
    private UUID fileId;
    /** See {@link FileBindingType}. */
    private String targetType;
    /** ID of the target this file is bound to (meaning depends on {@link FileBindingType}). */
    private UUID targetId;
    /** ID of the workspace the binding belongs to. */
    private UUID workspaceId;
    /** ID of the project the binding belongs to. */
    private UUID projectId;
    /** ID of the user who created the binding. */
    private UUID createdBy;

    /** Soft-delete flag: {@code false} = active, {@code true} = soft-deleted. */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** When the binding was soft-deleted (lifecycle field, written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** ID of the user who soft-deleted the binding. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Timestamp after which the underlying object may be hard-deleted (30-day restore window). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Soft-delete lifecycle version (written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
