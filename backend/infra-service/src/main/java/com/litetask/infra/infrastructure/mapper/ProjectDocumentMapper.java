package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.infra.domain.file.ProjectDocumentEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link ProjectDocumentEntity}, persisted in the {@code project_documents}
 * table.
 * <p>
 * Metadata for RAG-indexed documents (uploaded via infra-service, indexed by ai-service). Covers the
 * recoverable-delete / restore lifecycle, the trash list ({@link #selectTrashByProjectPage}), the
 * generic File API lookup ({@link #selectByFileAssetId}, which keeps the document aggregate
 * consistent with its file asset) and parent-purge bulk soft-delete (plan §9.4).
 */
@Mapper
public interface ProjectDocumentMapper extends BaseMapper<ProjectDocumentEntity> {

    /**
     * Expand-phase soft delete: writes the recoverable-delete lifecycle columns AND flips the legacy
     * boolean {@code deleted}. The {@code WHERE deleted_at IS NULL} guard makes a repeat delete a
     * no-op (does NOT refresh {@code deleted_at} or extend {@code purge_after}).
     */
    @Update("UPDATE project_documents SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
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
    @Update("UPDATE project_documents SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /** Locks and returns the SOFT-DELETED document row for {@code FOR UPDATE}. Bypasses @TableLogic. */
    @Select("SELECT * FROM project_documents WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    ProjectDocumentEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Paginates the SOFT-DELETED documents of one project (the trash list), newest-deleted first.
     *
     * <p>{@code uploaderFilter} scopes the list to one uploader's own deleted documents (plan §2.6: a
     * non-admin member sees only their own; null = all, for a Workspace/Project admin). Applied in SQL
     * so pagination is correct.
     */
    @Select("<script>SELECT * FROM project_documents WHERE project_id = #{projectId} AND deleted_at IS NOT NULL "
            + "<if test='uploaderFilter != null'>AND created_by = #{uploaderFilter}</if> "
            + "ORDER BY deleted_at DESC</script>")
    IPage<ProjectDocumentEntity> selectTrashByProjectPage(IPage<ProjectDocumentEntity> page,
                                                           @Param("projectId") UUID projectId,
                                                           @Param("uploaderFilter") UUID uploaderFilter);

    /**
     * The project_documents row backed by {@code fileAssetId} (any delete state), or null. Raw SQL
     * (bypasses @TableLogic) so the generic File API can find the document to soft-delete / restore
     * alongside its file_asset - without this, deleting a PROJECT_DOCUMENT-bound file via the generic
     * API would leave an active document row pointing at a deleted file (aggregate break, plan §9.1).
     */
    @Select("SELECT * FROM project_documents WHERE file_asset_id = #{fileAssetId}")
    ProjectDocumentEntity selectByFileAssetId(@Param("fileAssetId") UUID fileAssetId);

    // --- parent-purge enqueue support (plan §9.4) ---
    // Bulk soft-delete of documents under a purged parent so ObjectCleanupJob finalizeCompleted can
    // hard-delete them. deleted_by = NULL (system purge).

    /** Soft-deletes every active document under a workspace. */
    @Update("UPDATE project_documents SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE workspace_id = #{workspaceId} AND deleted_at IS NULL")
    int softDeleteAllByWorkspace(@Param("workspaceId") UUID workspaceId,
                                 @Param("deletedAt") Instant deletedAt,
                                 @Param("purgeAfter") Instant purgeAfter,
                                 @Param("updatedAt") LocalDateTime updatedAt);

    /** Soft-deletes every active document under a project. */
    @Update("UPDATE project_documents SET deleted = true, deleted_at = #{deletedAt}, deleted_by = NULL, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE project_id = #{projectId} AND deleted_at IS NULL")
    int softDeleteAllByProject(@Param("projectId") UUID projectId,
                               @Param("deletedAt") Instant deletedAt,
                               @Param("purgeAfter") Instant purgeAfter,
                               @Param("updatedAt") LocalDateTime updatedAt);
}
