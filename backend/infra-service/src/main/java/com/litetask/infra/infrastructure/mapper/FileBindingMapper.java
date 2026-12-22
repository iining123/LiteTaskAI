package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.file.FileBindingEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link FileBindingEntity}, persisted in the {@code file_bindings} table.
 * <p>
 * Represents the link between a file asset and its owning workspace/project/issue. The single-file
 * soft-delete/restore methods here are written in the SAME transaction as the matching
 * {@link FileAssetMapper} operations so an asset and its binding(s) share one purge window and are
 * always restored together; the bulk methods are parent-purge enqueue support (plan §9.4) and set
 * {@code deleted_by = NULL} because a system purge has no actor.
 */
@Mapper
public interface FileBindingMapper extends BaseMapper<FileBindingEntity> {

    /**
     * Soft-deletes ALL active bindings of one file (an asset typically has a single binding, but the
     * schema allows several). Written in the SAME transaction as the {@link FileAssetMapper#softDeleteById}
     * call so the asset and its binding(s) share one {@code deleted_at / purge_after} window and are
     * always restored together.
     */
    @Update("UPDATE file_bindings SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE file_id = #{fileId} AND deleted_at IS NULL")
    int softDeleteByFileId(@Param("fileId") UUID fileId,
                           @Param("deletedBy") UUID deletedBy,
                           @Param("deletedAt") Instant deletedAt,
                           @Param("purgeAfter") Instant purgeAfter,
                           @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Restores ALL soft-deleted bindings of one file whose purge deadline has not elapsed. Mirrors
     * {@link FileAssetMapper#restoreById}; 0 affected rows for a binding past its deadline is handled
     * by the caller (the asset restore is the gatekeeper).
     */
    @Update("UPDATE file_bindings SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE file_id = #{fileId} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreByFileId(@Param("fileId") UUID fileId,
                        @Param("now") Instant now,
                        @Param("updatedAt") LocalDateTime updatedAt);

    // --- parent-purge enqueue support (plan §9.4) ---
    // Bulk soft-delete of bindings under a purged parent, so the ObjectCleanupJob active-binding
    // guard passes and finalizeCompleted can hard-delete them. deleted_by = NULL (system purge).

    /** Soft-deletes every active binding under a workspace. */
    @Update("UPDATE file_bindings SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE workspace_id = #{workspaceId} AND deleted_at IS NULL")
    int softDeleteAllByWorkspace(@Param("workspaceId") UUID workspaceId,
                                 @Param("deletedAt") Instant deletedAt,
                                 @Param("purgeAfter") Instant purgeAfter,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    /** Soft-deletes every active binding under a project. */
    @Update("UPDATE file_bindings SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE project_id = #{projectId} AND deleted_at IS NULL")
    int softDeleteAllByProject(@Param("projectId") UUID projectId,
                               @Param("deletedAt") Instant deletedAt,
                               @Param("purgeAfter") Instant purgeAfter,
                               @Param("updatedAt") LocalDateTime updatedAt);

    /** Soft-deletes the ISSUE_ATTACHMENT bindings of one issue (target_type='ISSUE_ATTACHMENT'). */
    @Update("UPDATE file_bindings SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE target_type = 'ISSUE_ATTACHMENT' AND target_id = #{targetId} AND deleted_at IS NULL")
    int softDeleteIssueAttachmentsByTarget(@Param("targetId") UUID targetId,
                                           @Param("deletedAt") Instant deletedAt,
                                           @Param("purgeAfter") Instant purgeAfter,
                                           @Param("updatedAt") LocalDateTime updatedAt);
}
