package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.issue.IssueStateEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueStateEntity}, persisting the {@code issue_states} table.
 * Extends the BaseMapper CRUD with the recoverable soft-delete lifecycle operations (active/deleted
 * row locking, conditional soft delete / restore, trash-page pagination) and the RAG reindex lookup
 * of active states by id.
 */
@Mapper
public interface IssueStateMapper extends BaseMapper<IssueStateEntity> {

    // --- Recoverable soft-delete lifecycle (mirror IssueMapper, but no legacy boolean) ---
    // issue_states has no `deleted` column, so the active filter is `deleted_at IS NULL` only.

    /** Locks and returns the ACTIVE state row ({@code deleted_at IS NULL}). Null = already deleted/missing. */
    @Select("SELECT * FROM issue_states WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    IssueStateEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /** Locks and returns the SOFT-DELETED state row ({@code deleted_at IS NOT NULL}). Null = active/missing. */
    @Select("SELECT * FROM issue_states WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    IssueStateEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /** Soft delete: writes the lifecycle columns. {@code WHERE deleted_at IS NULL} makes a repeat delete a no-op. */
    @Update("UPDATE issue_states SET deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /** Clears the lifecycle columns. {@code purge_after > now} enforces the restore window. */
    @Update("UPDATE issue_states SET deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /** Paginates the SOFT-DELETED states of one project (the trash list), newest-deleted first. */
    @Select("SELECT * FROM issue_states WHERE project_id = #{projectId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC")
    IPage<IssueStateEntity> selectTrashPage(IPage<IssueStateEntity> page, @Param("projectId") UUID projectId);

    /**
     * Lists the ACTIVE states whose id is in {@code stateIds} (RAG workspace-scope reindex context,
     * blocking issue #3). Raw SQL bypasses {@code @TableLogic}; {@code deleted_at IS NULL} is
     * explicit, so a soft-deleted state's name is dropped (matching {@code getIssueDetail}).
     */
    @Select("<script>SELECT * FROM issue_states WHERE deleted_at IS NULL AND id IN "
            + "<foreach collection='stateIds' item='sid' open='(' separator=',' close=')'>#{sid}</foreach>"
            + "</script>")
    java.util.List<IssueStateEntity> selectActiveByIds(@Param("stateIds") java.util.List<UUID> stateIds);
}
