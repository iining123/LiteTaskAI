package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.user.UserCandidateVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;
import java.util.UUID;

/**
 * Read-only mapper (does not extend {@link BaseMapper}) for member-invite candidate lookups:
 * joins {@code identity.users_auth} with {@code core.user_profiles} and the relevant membership
 * table to list users who can still be invited into a workspace or project.
 */
@Mapper
public interface UserCandidateMapper {

    /**
     * Paginates ACTIVE users who are NOT yet members of the given workspace (invite candidates),
     * with an optional email / display-name keyword filter; ordered newest-user first. Users
     * already present in {@code workspace_members} are excluded.
     */
    @Select("<script>" +
            "SELECT u.id AS user_id, u.email, " +
            "COALESCE(p.display_name, u.display_name) AS display_name, " +
            "COALESCE(p.avatar_file_id, u.avatar_file_id) AS avatar_file_id, " +
            "u.status " +
            "FROM identity.users_auth u " +
            "LEFT JOIN core.user_profiles p ON p.user_id = u.id " +
            "WHERE u.status = 'ACTIVE' " +
            "AND NOT EXISTS (" +
            "  SELECT 1 FROM core.workspace_members wm " +
            "  WHERE wm.workspace_id = #{workspaceId} AND wm.user_id = u.id" +
            ") " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (u.email ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "OR u.display_name ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "OR p.display_name ILIKE CONCAT('%', #{keyword}::text, '%')) " +
            "</if>" +
            "ORDER BY u.created_at DESC" +
            "</script>")
    List<UserCandidateVO> selectWorkspaceMemberCandidates(IPage<?> page,
                                                           @Param("workspaceId") UUID workspaceId,
                                                           @Param("keyword") String keyword);

    /**
     * Paginates ACTIVE workspace members who are NOT yet members of the given project (invite
     * candidates), with an optional email / display-name keyword filter; ordered newest-user
     * first. Candidates are scoped to members of the project's workspace, and users already in
     * {@code project_members} are excluded.
     */
    @Select("<script>" +
            "SELECT u.id AS user_id, u.email, " +
            "COALESCE(p.display_name, u.display_name) AS display_name, " +
            "COALESCE(p.avatar_file_id, u.avatar_file_id) AS avatar_file_id, " +
            "u.status " +
            "FROM core.projects pr " +
            "JOIN core.workspace_members wm ON wm.workspace_id = pr.workspace_id " +
            "JOIN identity.users_auth u ON u.id = wm.user_id " +
            "LEFT JOIN core.user_profiles p ON p.user_id = u.id " +
            "WHERE pr.id = #{projectId} " +
            "AND u.status = 'ACTIVE' " +
            "AND NOT EXISTS (" +
            "  SELECT 1 FROM core.project_members pm " +
            "  WHERE pm.project_id = pr.id AND pm.user_id = u.id" +
            ") " +
            "<if test='keyword != null and keyword != \"\"'>" +
            "AND (u.email ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "OR u.display_name ILIKE CONCAT('%', #{keyword}::text, '%') " +
            "OR p.display_name ILIKE CONCAT('%', #{keyword}::text, '%')) " +
            "</if>" +
            "ORDER BY u.created_at DESC" +
            "</script>")
    List<UserCandidateVO> selectProjectMemberCandidates(IPage<?> page,
                                                        @Param("projectId") UUID projectId,
                                                        @Param("keyword") String keyword);
}
