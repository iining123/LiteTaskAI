package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberVO;
import com.litetask.core.domain.workspace.WorkspaceWithRoleVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for the {@code core.workspaces} table, backed by {@link WorkspaceEntity}.
 * Besides {@link BaseMapper} CRUD it provides paginated user / member lookups, the
 * recoverable-delete lifecycle methods, and the owner-scoped trash listing.
 */
@Mapper
public interface WorkspaceMapper extends BaseMapper<WorkspaceEntity> {

    /**
     * Paginates the workspaces {@code userId} is a member of, joined with the member's role as
     * {@code user_role}. Filters on {@code deleted = false} plus an optional name keyword (ILIKE);
     * ordered newest-created first. Used by the workspace list.
     */
    @Select("<script>" +
            "SELECT w.*, wm.role as user_role FROM core.workspaces w " +
            "JOIN core.workspace_members wm ON w.id = wm.workspace_id " +
            "WHERE wm.user_id = #{userId} AND w.deleted = false " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND w.name ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "</if>" +
            "ORDER BY w.created_at DESC" +
            "</script>")
    List<WorkspaceWithRoleVO> selectUserWorkspaces(IPage<?> page, @Param("userId") UUID userId, @Param("keyword") String keyword);

    /**
     * Paginates the members of a workspace (role, email, display name, avatar, joined-at), with
     * an optional display-name / email keyword filter; ordered by join time ascending.
     */
    @Select("<script>" +
            "SELECT wm.id, wm.workspace_id, wm.user_id, u.email, COALESCE(p.display_name, u.display_name) as display_name, p.avatar_file_id, wm.role, wm.created_at as joined_at " +
            "FROM core.workspace_members wm " +
            "LEFT JOIN core.user_profiles p ON wm.user_id = p.user_id " +
            "LEFT JOIN identity.users_auth u ON wm.user_id = u.id " +
            "WHERE wm.workspace_id = #{workspaceId} " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (p.display_name ILIKE CONCAT('%', #{keyword}::text, '%') OR u.email ILIKE CONCAT('%', #{keyword}::text, '%') OR u.display_name ILIKE CONCAT('%', #{keyword}::text, '%')) " +
            "</if>" +
            "ORDER BY wm.created_at ASC" +
            "</script>")
    List<WorkspaceMemberVO> selectWorkspaceMembers(IPage<?> page, @Param("workspaceId") UUID workspaceId, @Param("keyword") String keyword);

    /**
     * Returns a single workspace-membership row (role, email, display name, avatar, joined-at) by
     * its member id.
     *
     * @param memberId the workspace-membership id
     * @return the membership row, or {@code null} when no such membership exists
     */
    @Select("SELECT wm.id, wm.workspace_id, wm.user_id, u.email, COALESCE(p.display_name, u.display_name) as display_name, " +
            "p.avatar_file_id, wm.role, wm.created_at as joined_at " +
            "FROM core.workspace_members wm " +
            "LEFT JOIN core.user_profiles p ON wm.user_id = p.user_id " +
            "LEFT JOIN identity.users_auth u ON wm.user_id = u.id " +
            "WHERE wm.id = #{memberId}")
    WorkspaceMemberVO selectWorkspaceMemberById(@Param("memberId") UUID memberId);

    // --- Recoverable soft-delete lifecycle (mirror IssueMapper; plan §4.6 / task card B) ---

    /**
     * Locks and returns the ACTIVE workspace row ({@code deleted_at IS NULL}) for {@code FOR UPDATE}.
     * Raw SQL bypasses {@code @TableLogic}, so the {@code deleted_at IS NULL} filter is explicit.
     * Returns {@code null} when the workspace is already soft-deleted (or missing): a repeat delete
     * is idempotent - returns without refreshing {@code deleted_at} / extending {@code purge_after}.
     */
    @Select("SELECT * FROM core.workspaces WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    WorkspaceEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /**
     * Locks and returns the SOFT-DELETED workspace row ({@code deleted_at IS NOT NULL}) for
     * {@code FOR UPDATE}. Raw SQL bypasses {@code @TableLogic}. Used by the restore path; returns
     * {@code null} when the workspace is active or missing (caller surfaces that as not-found).
     */
    @Select("SELECT * FROM core.workspaces WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    WorkspaceEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Expand-phase soft delete: writes the recoverable-delete lifecycle columns AND flips the legacy
     * boolean {@code deleted} in one conditional update. The {@code WHERE deleted_at IS NULL} guard
     * makes a repeat delete a no-op (returns 0): it does NOT refresh {@code deleted_at} or extend
     * {@code purge_after}. {@code updated_at} is set from the same injected Clock as the lifecycle
     * timestamps.
     *
     * @return affected row count: 1 on first delete, 0 on a repeat delete (already deleted)
     */
    @Update("UPDATE core.workspaces SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Clears the recoverable-delete lifecycle columns and the legacy boolean {@code deleted}. The
     * {@code WHERE deleted_at IS NOT NULL AND purge_after > #{now}} guard means restore succeeds only
     * strictly before the purge deadline; once {@code now >= purge_after} it matches 0 rows and the
     * caller surfaces {@code RESOURCE_RESTORE_EXPIRED}. This also closes the restore-vs-expiry race
     * under the {@code FOR UPDATE} lock held by {@link #selectDeletedByIdForUpdate}.
     *
     * @return affected row count: 1 on successful restore, 0 if already expired / not deleted
     */
    @Update("UPDATE core.workspaces SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Paginates the SOFT-DELETED workspaces the given user OWNS (the trash list), newest-deleted
     * first. Scoped to the user's retained {@code workspace_members} OWNER rows: a non-owner never
     * sees another workspace's deleted entry, even by id. Expired rows are still listed (as not
     * restorable) until the async physical purge runs.
     */
    @Select("SELECT w.* FROM core.workspaces w "
            + "JOIN core.workspace_members wm ON w.id = wm.workspace_id "
            + "WHERE wm.user_id = #{ownerUserId} AND wm.role = 'OWNER' AND w.deleted_at IS NOT NULL "
            + "ORDER BY w.deleted_at DESC")
    IPage<WorkspaceEntity> selectTrashPageForOwner(IPage<WorkspaceEntity> page, @Param("ownerUserId") UUID ownerUserId);
}
