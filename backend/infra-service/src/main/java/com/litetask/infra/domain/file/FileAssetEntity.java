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
 * Recoverable soft-delete lifecycle fields (V6 {@code V6__retention_expand.sql}) are written only by
 * the explicit soft-delete / restore SQL in {@link com.litetask.infra.infrastructure.mapper.FileAssetMapper},
 * never by {@code updateById} - hence {@link FieldStrategy#NEVER} on update. They stay in sync with
 * the legacy boolean {@link #deleted} flag (Expand-phase dual write) so existing {@code deleted = false}
 * reads and {@code @TableLogic} keep excluding soft-deleted rows, while the S3 object is retained for
 * the 30-day restore window (the delete path no longer calls {@code deleteObject}).
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("file_assets")
public class FileAssetEntity extends BaseEntity {
    /** ID of the workspace the file belongs to. */
    private UUID workspaceId;
    /** ID of the project the file belongs to. */
    private UUID projectId;
    /** Object-storage bucket where the file is stored. */
    private String bucket;
    /** Object-storage key of the file. */
    private String objectKey;
    /** Original client-supplied filename. */
    private String originalFilename;
    /** MIME content type of the file. */
    private String contentType;
    /** Size of the file in bytes. */
    private Long sizeBytes;
    /** SHA-256 hash of the file content. */
    private String sha256;
    /** ID of the user who uploaded the file. */
    private UUID uploadedBy;
    /** See {@link FileCategory}. */
    private String category;

    /** Soft-delete flag: {@code false} = active, {@code true} = soft-deleted. */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** When the file was soft-deleted (lifecycle field, written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** ID of the user who soft-deleted the file. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Timestamp after which the S3 object may be hard-deleted (30-day restore window). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Soft-delete lifecycle version (written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
