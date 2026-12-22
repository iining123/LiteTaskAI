package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberVO;
import com.litetask.core.domain.project.ProjectWithRoleVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for the {@code core.projects} table, backed by {@link ProjectEntity}.
 * Besides {@link BaseMapper} CRUD it provides FOR UPDATE row locks, paginated
 * workspace-scoped project / member lookups, the recoverable-delete lifecycle methods, and the
 * RAG reindex / cross-service queries described per method below.
 */
@Mapper
public interface ProjectMapper extends BaseMapper<ProjectEntity> {

    /**
     * Locks and returns the project row by id with {@code SELECT ... FOR UPDATE}, regardless of
     * soft-delete state. Raw SQL bypasses {@code @TableLogic}. Used only for the issue-number
     * counter; the delete path uses the active-row variant {@link #selectActiveByIdForUpdate}.
     *
     * @param id the project id
     * @return the project row, or {@code null} when no such project exists
     */
    @Select("SELECT * FROM core.projects WHERE id = #{id} FOR UPDATE")
    ProjectEntity selectByIdForUpdate(@Param("id") UUID id);

    /**
     * Paginates the ACTIVE projects of one workspace that {@code userId} is a member of, joined
     * with the member's role as {@code user_role}. Filters on {@code deleted = false} plus
     * optional name keyword (ILIKE) and status; ordered newest-created first. Used by the
     * workspace project list.
     */
    @Select("<script>" +
            "SELECT p.*, pm.role as user_role FROM core.projects p " +
            "INNER JOIN core.project_members pm ON p.id = pm.project_id AND pm.user_id = #{userId} " +
            "WHERE p.workspace_id = #{workspaceId} AND p.deleted = false " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND p.name ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "</if>" +
            "<if test='status != null and status != \"\"'>" +
            "AND p.status = #{status} " +
            "</if>" +
            "ORDER BY p.created_at DESC" +
            "</script>")
    List<ProjectWithRoleVO> selectWorkspaceProjects(IPage<?> page,
                                                    @Param("workspaceId") UUID workspaceId,
                                                    @Param("userId") UUID userId,
                                                    @Param("keyword") String keyword,
                                                    @Param("status") String status);

    /**
     * Paginates the members of a project (role, email, display name, joined-at), with an optional
     * display-name / email keyword filter; ordered by join time ascending.
     */
    @Select("<script>" +
            "SELECT pm.id, pm.project_id, pm.user_id, u.email, COALESCE(p.display_name, u.display_name) as display_name, pm.role, pm.created_at as joined_at " +
            "FROM core.project_members pm " +
            "LEFT JOIN core.user_profiles p ON pm.user_id = p.user_id " +
            "LEFT JOIN identity.users_auth u ON pm.user_id = u.id " +
            "WHERE pm.project_id = #{projectId} " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (p.display_name ILIKE CONCAT('%', #{keyword}::text, '%') OR u.email ILIKE CONCAT('%', #{keyword}::text, '%') OR u.display_name ILIKE CONCAT('%', #{keyword}::text, '%')) " +
            "</if>" +
            "ORDER BY pm.created_at ASC" +
            "</script>")
    List<ProjectMemberVO> selectProjectMembers(IPage<?> page, @Param("projectId") UUID projectId, @Param("keyword") String keyword);

    /**
     * Returns a single project-membership row (role, email, display name, joined-at) by its
     * member id.
     *
     * @param memberId the project-membership id
     * @return the membership row, or {@code null} when no such membership exists
     */
    @Select("SELECT pm.id, pm.project_id, pm.user_id, u.email, COALESCE(p.display_name, u.display_name) as display_name, " +
            "pm.role, pm.created_at as joined_at " +
            "FROM core.project_members pm " +
            "LEFT JOIN core.user_profiles p ON pm.user_id = p.user_id " +
            "LEFT JOIN identity.users_auth u ON pm.user_id = u.id " +
            "WHERE pm.id = #{memberId}")
    ProjectMemberVO selectProjectMemberById(@Param("memberId") UUID memberId);

    // --- Recoverable soft-delete lifecycle (mirror IssueMapper; plan §4.6 / task card B) ---

    /**
     * Locks and returns the ACTIVE project row ({@code deleted_at IS NULL}) for {@code FOR UPDATE}.
     * Raw SQL bypasses {@code @TableLogic}, so the {@code deleted_at IS NULL} filter is explicit.
     * Returns {@code null} when the project is already soft-deleted (or missing): a repeat delete is
     * idempotent. Distinct from {@link #selectByIdForUpdate} (which has no deleted filter and is used
     * only for the issue-number counter).
     */
    @Select("SELECT * FROM core.projects WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    ProjectEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /**
     * Locks and returns the SOFT-DELETED project row ({@code deleted_at IS NOT NULL}) for
     * {@code FOR UPDATE}. Raw SQL bypasses {@code @TableLogic}. Used by the restore path; returns
     * {@code null} when the project is active or missing.
     */
    @Select("SELECT * FROM core.projects WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    ProjectEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Expand-phase soft delete: writes the recoverable-delete lifecycle columns AND flips the legacy
     * boolean {@code deleted} in one conditional update. The {@code WHERE deleted_at IS NULL} guard
     * makes a repeat delete a no-op (returns 0): it does NOT refresh {@code deleted_at} or extend
     * {@code purge_after}.
     *
     * @return affected row count: 1 on first delete, 0 on a repeat delete (already deleted)
     */
    @Update("UPDATE core.projects SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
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
     * caller surfaces {@code RESOURCE_RESTORE_EXPIRED}. Closes the restore-vs-expiry race under the
     * {@code FOR UPDATE} lock held by {@link #selectDeletedByIdForUpdate}.
     *
     * @return affected row count: 1 on successful restore, 0 if already expired / not deleted
     */
    @Update("UPDATE core.projects SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Paginates the SOFT-DELETED projects of one workspace (the trash list), newest-deleted first.
     * Raw SQL bypasses {@code @TableLogic}; the {@code deleted_at IS NOT NULL} filter is explicit.
     * Expired rows are still listed (as not restorable) until the async physical purge runs.
     */
    @Select("SELECT * FROM core.projects WHERE workspace_id = #{workspaceId} AND deleted_at IS NOT NULL ORDER BY deleted_at DESC")
    IPage<ProjectEntity> selectTrashPage(IPage<ProjectEntity> page, @Param("workspaceId") UUID workspaceId);

    /**
     * Paginates the SOFT-DELETED projects of one workspace that {@code userId} is a PROJECT_ADMIN of
     * (plan §2.6 / blocking review issue #2: a PROJECT_ADMIN must only see the projects they
     * administer, not every deleted project in the workspace). Used when the caller is a
     * PROJECT_ADMIN but NOT a workspace OWNER/ADMIN; workspace OWNER/ADMIN use {@link #selectTrashPage}
     * (all projects). Joins {@code project_members} (retained on soft-delete) with no
     * {@code deleted_at} filter on the member side.
     */
    @Select("SELECT p.* FROM core.projects p "
            + "JOIN core.project_members pm ON pm.project_id = p.id "
            + "WHERE p.workspace_id = #{workspaceId} AND p.deleted_at IS NOT NULL "
            + "AND pm.user_id = #{userId} AND pm.role = 'PROJECT_ADMIN' "
            + "ORDER BY p.deleted_at DESC")
    IPage<ProjectEntity> selectTrashPageForProjectAdmin(IPage<ProjectEntity> page,
                                                        @Param("workspaceId") UUID workspaceId,
                                                        @Param("userId") UUID userId);

    /**
     * Lists the workspace's ACTIVE projects (id / workspace_id / identifier only) for the RAG
     * workspace-scope reindex context (plan §10.3, blocking issue #3). Raw SQL bypasses
     * {@code @TableLogic}; {@code deleted_at IS NULL} is explicit. An independently-deleted project
     * is excluded (its RAG was already scope-deleted on its own delete event).
     */
    @Select("SELECT id, workspace_id, identifier FROM core.projects "
            + "WHERE workspace_id = #{workspaceId} AND deleted_at IS NULL")
    java.util.List<ProjectEntity> selectActiveByWorkspace(@Param("workspaceId") UUID workspaceId);

    /**
     * Returns the workspace a project belongs to, regardless of soft-delete state (raw SQL bypasses
     * {@code @TableLogic}). Used by the internal {@code /internal/api/v1/projects/{id}/workspace-id}
     * endpoint so infra-service can verify a client-supplied {@code (projectId, workspaceId)} pair
     * actually matches (blocking issue: cross-workspace trash-list authorization). Returns {@code null}
     * when the project does not exist.
     */
    @Select("SELECT workspace_id FROM core.projects WHERE id = #{id}")
    UUID selectWorkspaceIdById(@Param("id") UUID id);
}
