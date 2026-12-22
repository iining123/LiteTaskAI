package com.litetask.core.application.permission;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.common.core.exception.BizException;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import org.springframework.stereotype.Service;
import java.util.Arrays;
import java.util.UUID;

/**
 * Cache-backed implementation of {@link PermissionService}.
 *
 * <p>Every check first resolves the caller's role via {@link PermissionCache} (1h TTL; a
 * missing role is negative-cached as {@link PermissionCache#NONE_ROLE}) and falls back to the
 * {@code workspace_members} / {@code project_members} tables on a cache miss, re-populating
 * the cache. A workspace or project that is missing or soft-deleted - or a project whose
 * parent workspace is soft-deleted - always resolves to {@code null}, so a deleted resource
 * cannot be reached through a stale member row. All {@code require*} and boolean methods are
 * fail-closed: any unresolved or unknown role denies the action.
 *
 * <p>The acting user id is not resolved here; callers pass it in (the authenticated user id
 * established by the controller/security layer). Callers that mutate memberships or roles must
 * evict the affected entries via {@link PermissionCache}'s {@code evict*} methods so stale
 * grants or denials are not served.
 */
@Service
public class PermissionServiceImpl implements PermissionService {

    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkspaceMapper workspaceMapper;
    private final ProjectMapper projectMapper;
    private final PermissionCache permissionCache;

    public PermissionServiceImpl(WorkspaceMemberMapper workspaceMemberMapper,
                                 ProjectMemberMapper projectMemberMapper,
                                 WorkspaceMapper workspaceMapper,
                                 ProjectMapper projectMapper,
                                 PermissionCache permissionCache) {
        this.workspaceMemberMapper = workspaceMemberMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.workspaceMapper = workspaceMapper;
        this.projectMapper = projectMapper;
        this.permissionCache = permissionCache;
    }

    private WorkspaceRole getWorkspaceRoleInternal(UUID workspaceId, UUID userId) {
        if (workspaceId == null || userId == null) {
            return null;
        }
        WorkspaceEntity ws = workspaceMapper.selectById(workspaceId);
        if (ws == null || Boolean.TRUE.equals(ws.getDeleted())) {
            return null;
        }
        String cacheRole = permissionCache.getWorkspaceRole(workspaceId, userId);
        if (cacheRole != null) {
            if (PermissionCache.NONE_ROLE.equals(cacheRole)) {
                return null;
            }
            try {
                return WorkspaceRole.valueOf(cacheRole);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        WorkspaceMemberEntity member = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId)
        );

        if (member != null && member.getRole() != null) {
            permissionCache.setWorkspaceRole(workspaceId, userId, member.getRole().name());
            return member.getRole();
        } else {
            permissionCache.setWorkspaceRole(workspaceId, userId, PermissionCache.NONE_ROLE);
            return null;
        }
    }

    private ProjectRole getProjectRoleInternal(UUID projectId, UUID userId) {
        if (projectId == null || userId == null) {
            return null;
        }
        ProjectEntity proj = projectMapper.selectById(projectId);
        if (proj == null || Boolean.TRUE.equals(proj.getDeleted())) {
            return null;
        }
        // Parent workspace must also be active: a project under a soft-deleted workspace is
        // effectively invisible (plan §1.4 / §5.5 - "Project valid = project.active AND workspace.active").
        // selectById uses @TableLogic, so a soft-deleted workspace resolves to null. Cache hits for
        // projects under a since-deleted workspace are evicted by the workspace delete/restore path
        // (WorkspaceApplicationService), so this check is the cache-miss backstop that closes the
        // "deleted workspace, project still reachable via project_members" bypass.
        WorkspaceEntity ws = workspaceMapper.selectById(proj.getWorkspaceId());
        if (ws == null || Boolean.TRUE.equals(ws.getDeleted())) {
            return null;
        }
        String cacheRole = permissionCache.getProjectRole(projectId, userId);
        if (cacheRole != null) {
            if (PermissionCache.NONE_ROLE.equals(cacheRole)) {
                return null;
            }
            try {
                return ProjectRole.valueOf(cacheRole);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }

        ProjectMemberEntity member = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, userId)
        );

        if (member != null && member.getRole() != null) {
            permissionCache.setProjectRole(projectId, userId, member.getRole().name());
            return member.getRole();
        } else {
            permissionCache.setProjectRole(projectId, userId, PermissionCache.NONE_ROLE);
            return null;
        }
    }

    /**
     * Cache-resolved workspace membership check; throws {@code FORBIDDEN} when the user has no
     * role in an active {@code workspaceId}.
     */
    @Override
    public void requireWorkspaceMember(UUID workspaceId, UUID userId) {
        WorkspaceRole role = getWorkspaceRoleInternal(workspaceId, userId);
        if (role == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Not a workspace member");
        }
    }

    /**
     * Cache-resolved workspace role check; throws {@code FORBIDDEN} when the user is not a
     * member, or when their role matches none of {@code roles}.
     */
    @Override
    public void requireWorkspaceRole(UUID workspaceId, UUID userId, WorkspaceRole... roles) {
        WorkspaceRole userRole = getWorkspaceRoleInternal(workspaceId, userId);
        if (userRole == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Not a workspace member");
        }
        boolean matched = Arrays.stream(roles).anyMatch(r -> r == userRole);
        if (!matched) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Workspace permission denied");
        }
    }

    /**
     * Cache-resolved project membership check; throws {@code FORBIDDEN} when the user has no
     * role in an active {@code projectId} (parent workspace also active).
     */
    @Override
    public void requireProjectMember(UUID projectId, UUID userId) {
        ProjectRole role = getProjectRoleInternal(projectId, userId);
        if (role == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Not a project member");
        }
    }

    /**
     * Cache-resolved project role check; throws {@code FORBIDDEN} when the user is not a
     * member, or when their role matches none of {@code roles}.
     */
    @Override
    public void requireProjectRole(UUID projectId, UUID userId, ProjectRole... roles) {
        ProjectRole userRole = getProjectRoleInternal(projectId, userId);
        if (userRole == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Not a project member");
        }
        boolean matched = Arrays.stream(roles).anyMatch(r -> r == userRole);
        if (!matched) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Project permission denied");
        }
    }

    /**
     * True when the user has any resolvable project role; false when the project or its parent
     * workspace is missing or soft-deleted.
     */
    @Override
    public boolean canReadProject(UUID projectId, UUID userId) {
        return getProjectRoleInternal(projectId, userId) != null;
    }

    /**
     * True when the user is a PROJECT_ADMIN or DEVELOPER of an active project; false otherwise.
     */
    @Override
    public boolean canWriteIssue(UUID projectId, UUID userId) {
        ProjectRole role = getProjectRoleInternal(projectId, userId);
        return role == ProjectRole.PROJECT_ADMIN || role == ProjectRole.DEVELOPER;
    }

    /**
     * True when the user is the PROJECT_ADMIN of an active project; false otherwise.
     */
    @Override
    public boolean isProjectAdmin(UUID projectId, UUID userId) {
        ProjectRole role = getProjectRoleInternal(projectId, userId);
        return role == ProjectRole.PROJECT_ADMIN;
    }
}
