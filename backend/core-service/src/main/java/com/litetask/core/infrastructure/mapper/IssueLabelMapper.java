package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.issue.IssueLabelEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueLabelEntity}, persisting the {@code issue_labels} table.
 * Extends the BaseMapper CRUD with the recoverable soft-delete lifecycle operations (active/deleted
 * row locking, conditional soft delete / restore, trash-page pagination), a raw duplicate-name
 * count that includes soft-deleted rows (name retention), and the RAG reindex lookup of active
 * labels by id.
 */
@Mapper
public interface IssueLabelMapper extends BaseMapper<IssueLabelEntity> {

    // --- Recoverable soft-delete lifecycle (mirror IssueMapper, but no legacy boolean) ---
    // issue_labels has no `deleted` column, so the active filter is `deleted_at IS NULL` only.

    /** Locks and returns the ACTIVE label row ({@code deleted_at IS NULL}). Null = already deleted/missing. */
    @Select("SELECT * FROM issue_labels WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    IssueLabelEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /** Locks and returns the SOFT-DELETED label row ({@code deleted_at IS NOT NULL}). Null = active/missing. */
    @Select("SELECT * FROM issue_labels WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    IssueLabelEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /** Soft delete: writes the lifecycle columns. {@code WHERE deleted_at IS NULL} makes a repeat delete a no-op. */
    @Update("UPDATE issue_labels SET deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /** Clears the lifecycle columns. {@code purge_after > now} enforces the restore window. */
    @Update("UPDATE issue_labels SET deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /** Paginates the SOFT-DELETED labels of one project (the trash list), newest-deleted first. */
    @Select("SELECT * FROM issue_labels WHERE project_id = #{projectId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC")
    IPage<IssueLabelEntity> selectTrashPage(IPage<IssueLabelEntity> page, @Param("projectId") UUID projectId);

    /**
     * Counts labels with the given name in a project, INCLUDING soft-deleted rows. Raw SQL bypasses
     * {@code @TableLogic} so the create/rename duplicate check sees names still reserved by trashed
     * labels (the UNIQUE index {@code (project_id, name)} covers all rows), surfacing a clean 409
     * instead of a DB unique-violation 500 (plan §2.5 name retention).
     */
    @Select("SELECT COUNT(*) FROM issue_labels WHERE project_id = #{projectId} AND name = #{name}")
    long countByNameAllStates(@Param("projectId") UUID projectId, @Param("name") String name);

    /**
     * Lists the ACTIVE labels whose id is in {@code labelIds} (RAG workspace-scope reindex context,
     * blocking issue #3). Raw SQL bypasses {@code @TableLogic}; {@code deleted_at IS NULL} is
     * explicit, so a soft-deleted label's name is dropped from the RAG context (matching
     * {@code getIssueDetail}, which filters deleted labels).
     */
    @Select("<script>SELECT * FROM issue_labels WHERE deleted_at IS NULL AND id IN "
            + "<foreach collection='labelIds' item='lid' open='(' separator=',' close=')'>#{lid}</foreach>"
            + "</script>")
    java.util.List<IssueLabelEntity> selectActiveByIds(@Param("labelIds") java.util.List<UUID> labelIds);
}
