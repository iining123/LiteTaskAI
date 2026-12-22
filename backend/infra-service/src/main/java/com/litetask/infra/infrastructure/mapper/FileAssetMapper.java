package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.infra.domain.file.FileAssetEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link FileAssetEntity}, persisted in the {@code file_assets} table - the
 * central store of infra-service file metadata.
 * <p>
 * Custom SQL covers the recoverable-delete lifecycle ({@link #softDeleteById} / {@link #restoreById}),
 * the trash list ({@link #selectTrashByProjectPage}), parent-purge enqueue support
 * ({@link #selectAllByWorkspace} and friends) and the independent-delete expiry scan
 * ({@link #selectExpiredForEnqueue}) that converts soft-deletes into durable S3-cleanup tasks. Every
 * delete/restore is a conditional single statement whose {@code deleted_at} guard makes it idempotent;
 * methods that bypass the {@code @TableLogic} filter for soft-deleted rows are noted in their own docs.
 */
@Mapper
public interface FileAssetMapper extends BaseMapper<FileAssetEntity> {

    /**
     * Expand-phase soft delete: writes the recoverable-delete lifecycle columns AND flips the legacy
     * boolean {@code deleted} in one conditional update. The {@code WHERE deleted_at IS NULL} guard
     * makes a repeat delete a no-op (does NOT refresh {@code deleted_at} or extend {@code purge_after}).
     */
    @Update("UPDATE file_assets SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Clears the lifecycle columns and the legacy boolean {@code deleted}. Only succeeds strictly
     * before the purge deadline ({@code purge_after > now}); otherwise 0 rows (caller surfaces
     * RESOURCE_RESTORE_EXPIRED).
     */
    @Update("UPDATE file_assets SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /** Locks and returns the SOFT-DELETED asset row for {@code FOR UPDATE}. Bypasses @TableLogic. */
    @Select("SELECT * FROM file_assets WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    FileAssetEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Paginates the SOFT-DELETED assets of one project (the trash list), newest-deleted first.
     *
     * <p>{@code uploaderFilter} scopes the list to one uploader's own deleted files (plan §2.6: a
     * non-admin member sees only their own; null = all, for a Workspace/Project admin). Applied in SQL
     * so pagination is correct.
     */
    @Select("<script>SELECT * FROM file_assets WHERE project_id = #{projectId} AND deleted_at IS NOT NULL "
            + "<if test='uploaderFilter != null'>AND uploaded_by = #{uploaderFilter}</if> "
            + "ORDER BY deleted_at DESC</script>")
    IPage<FileAssetEntity> selectTrashByProjectPage(IPage<FileAssetEntity> page,
                                                     @Param("projectId") UUID projectId,
                                                     @Param("uploaderFilter") UUID uploaderFilter);

    // --- parent-purge enqueue support (plan §9.4) ---
    // Raw SQL (no deleted_at filter) so a workspace/project purge enqueues cleanup for EVERY asset
    // under it, including ones still active (their binding is soft-deleted below so the cleanup guard
    // passes). deleted_by = NULL (system purge, no actor - plan §1.5).

    /** All assets under a workspace (any delete state) - raw, bypasses @TableLogic. */
    @Select("SELECT * FROM file_assets WHERE workspace_id = #{workspaceId}")
    List<FileAssetEntity> selectAllByWorkspace(@Param("workspaceId") UUID workspaceId);

    /** All assets under a project (any delete state) - raw, bypasses @TableLogic. */
    @Select("SELECT * FROM file_assets WHERE project_id = #{projectId}")
    List<FileAssetEntity> selectAllByProject(@Param("projectId") UUID projectId);

    /**
     * Assets bound to one issue as ISSUE_ATTACHMENT (the join bypasses @TableLogic on both tables).
     * Used on {@code issue.purged} to enqueue cleanup for the issue's attachment objects.
     */
    @Select("SELECT a.* FROM file_assets a "
            + "JOIN file_bindings b ON b.file_id = a.id "
            + "WHERE b.target_type = 'ISSUE_ATTACHMENT' AND b.target_id = #{targetId}")
    List<FileAssetEntity> selectIssueAttachmentAssetsByTarget(@Param("targetId") UUID targetId);

    /** Soft-deletes every active asset under a workspace (idempotent via {@code deleted_at IS NULL}). */
    @Update("UPDATE file_assets SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE workspace_id = #{workspaceId} AND deleted_at IS NULL")
    int softDeleteAllByWorkspace(@Param("workspaceId") UUID workspaceId,
                                 @Param("deletedAt") Instant deletedAt,
                                 @Param("purgeAfter") Instant purgeAfter,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    /** Soft-deletes every active asset under a project (idempotent via {@code deleted_at IS NULL}). */
    @Update("UPDATE file_assets SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE project_id = #{projectId} AND deleted_at IS NULL")
    int softDeleteAllByProject(@Param("projectId") UUID projectId,
                               @Param("deletedAt") Instant deletedAt,
                               @Param("purgeAfter") Instant purgeAfter,
                               @Param("updatedAt") LocalDateTime updatedAt);

    /** Soft-deletes a specific set of assets by id (issue-purge case). Idempotent via deleted_at IS NULL. */
    @Update("<script>UPDATE file_assets SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE deleted_at IS NULL AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int softDeleteAllByIds(@Param("ids") Collection<UUID> ids,
                           @Param("deletedAt") Instant deletedAt,
                           @Param("purgeAfter") Instant purgeAfter,
                           @Param("updatedAt") LocalDateTime updatedAt);

    // --- independent-delete expiry enqueue (plan §9.5, blocking issue #1) ---
    // A file/document deleted on its own is NOT under a purged parent, so no *.purged event enqueues
    // a cleanup task for it. Without this scan its S3 object + metadata would survive forever. The
    // expiry scanner selects assets whose 30-day purge_after has elapsed and that have no cleanup task
    // yet, then inserts one (deduped by uniq_object_cleanup_object). Raw SQL bypasses @TableLogic so
    // the soft-deleted rows are visible.

    /**
     * Soft-deleted assets whose purge window has elapsed ({@code purge_after <= now}) and that have
     * NO {@code object_cleanup_tasks} row on their {@code (bucket, object_key)} yet. Ordered
     * oldest-purge-first, limited for batched scanning. The {@code NOT EXISTS} keeps re-scans cheap
     * (already-enqueued assets are skipped at the DB, not via a wasted insert).
     */
    @Select("SELECT a.* FROM file_assets a "
            + "WHERE a.deleted_at IS NOT NULL AND a.purge_after IS NOT NULL AND a.purge_after <= #{now} "
            + "AND NOT EXISTS (SELECT 1 FROM object_cleanup_tasks t "
            + "WHERE t.bucket = a.bucket AND t.object_key = a.object_key) "
            + "ORDER BY a.purge_after, a.id LIMIT #{limit}")
    List<FileAssetEntity> selectExpiredForEnqueue(@Param("now") Instant now, @Param("limit") int limit);
}
