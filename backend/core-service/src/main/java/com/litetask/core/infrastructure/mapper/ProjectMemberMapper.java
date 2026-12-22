package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.project.ProjectMemberEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.UUID;

/**
 * MyBatis-Plus mapper for the {@code project_members} table, backed by
 * {@link ProjectMemberEntity}. In addition to {@link BaseMapper} CRUD it provides the
 * workspace-scoped PROJECT_ADMIN count used by the project-trash listing.
 */
@Mapper
public interface ProjectMemberMapper extends BaseMapper<ProjectMemberEntity> {

    /**
     * Count of projects in {@code workspaceId} for which {@code userId} is a PROJECT_ADMIN. Used by
     * the project-trash listing (plan §2.6, blocking issue #5) so the original PROJECT_ADMIN of a
     * deleted project can discover it in the workspace trash - not just the workspace OWNER/ADMIN.
     * Joins {@code project_members} to {@code projects} with no {@code deleted_at} filter, so a
     * PROJECT_ADMIN of a soft-deleted project (whose {@code project_members} row is retained) is
     * still counted.
     */
    @Select("SELECT count(*) FROM project_members pm "
            + "JOIN projects p ON pm.project_id = p.id "
            + "WHERE p.workspace_id = #{workspaceId} AND pm.user_id = #{userId} "
            + "AND pm.role = 'PROJECT_ADMIN'")
    int countProjectAdminsInWorkspace(@Param("workspaceId") UUID workspaceId,
                                      @Param("userId") UUID userId);
}
