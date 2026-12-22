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
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Recoverable soft-delete lifecycle fields (V6). Written by the explicit soft-delete / restore SQL
 * in {@link com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper}, in the SAME transaction
 * as the {@link FileAssetEntity} and {@link FileBindingEntity} lifecycle writes, so a document, its
 * asset and its binding are always deleted/restored together. See {@link FileAssetEntity}.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("project_documents")
public class ProjectDocumentEntity extends BaseEntity {
    /** ID of the project the document belongs to. */
    private UUID projectId;
    /** ID of the workspace the document belongs to. */
    private UUID workspaceId;
    /** ID of the backing {@link FileAssetEntity}. */
    private UUID fileAssetId;
    /** Document title. */
    private String title;
    /** Object-storage bucket containing the document. */
    private String bucket;
    /** Object-storage key of the document. */
    private String objectKey;
    /** See {@link ProjectDocumentStatus}. */
    private String status;
    /** When the document was indexed for RAG (set on {@link ProjectDocumentStatus#INDEXED}). */
    private LocalDateTime indexedAt;
    /** ID of the user who created the document. */
    private UUID createdBy;

    /** Soft-delete flag: {@code false} = active, {@code true} = soft-deleted. */
    @TableLogic(value = "false", delval = "true")
    private Boolean deleted;

    /** When the document was soft-deleted (lifecycle field, written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant deletedAt;

    /** ID of the user who soft-deleted the document. */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private UUID deletedBy;

    /** Timestamp after which the underlying object may be hard-deleted (30-day restore window). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private Instant purgeAfter;

    /** Soft-delete lifecycle version (written by soft-delete SQL). */
    @TableField(updateStrategy = FieldStrategy.NEVER)
    private long lifecycleVersion;
}
