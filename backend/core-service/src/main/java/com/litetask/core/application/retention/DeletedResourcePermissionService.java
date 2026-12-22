package com.litetask.core.application.retention;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.common.core.exception.BizException;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Permission checks for SOFT-DELETED (trash) resources (plan §2.6).
 *
 * <p>The normal {@code PermissionService} cannot authorize a restore: it resolves the resource via
 * {@code selectById}, which {@code @TableLogic} filters to active rows, so a deleted workspace /
 * project resolves to {@code null} and the call surfaces FORBIDDEN. This service instead checks the
 * RETAINED member rows ({@code workspace_members} / {@code project_members} are not removed on soft
 * delete) plus parent-resource validity.
 *
 * <p>Restoring a workspace requires the caller to be its original OWNER (workspace is a top-level
 * aggregate, so there is no parent to validate). Restoring a project requires the caller to be the
 * project's PROJECT_ADMIN or the parent workspace's OWNER/ADMIN, AND the parent workspace to still be
 * active (else {@code PARENT_RESOURCE_DELETED} - restore the workspace first).
 */
@Service
@RequiredArgsConstructor
public class DeletedResourcePermissionService {

    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkspaceMapper workspaceMapper;

    /**
     * Requires the user to be an OWNER of the (possibly soft-deleted) workspace, verified against the
     * retained {@code workspace_members} row.
     */
    public void requireWorkspaceOwnerRestorer(UUID workspaceId, UUID userId) {
        WorkspaceMemberEntity member = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId)
        );
        if (member == null || member.getRole() != WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only the workspace owner can restore this workspace");
        }
    }

    /**
     * Requires the user to be the project's PROJECT_ADMIN or the parent workspace's OWNER/ADMIN, AND
     * the parent workspace to be active.
     *
     * @param workspaceId the deleted project's parent workspace, loaded by the caller via
     *                    {@code selectDeletedByIdForUpdate} (the project itself is soft-deleted, so
     *                    the caller already has its row and passes the workspace id here)
     */
    public void requireProjectRestorer(UUID projectId, UUID workspaceId, UUID userId) {
        // Parent workspace must be active: selectById uses @TableLogic, so a soft-deleted workspace
        // resolves to null -> PARENT_RESOURCE_DELETED (restore the workspace first).
        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Workspace is deleted; restore the workspace first");
        }

        ProjectMemberEntity projectMember = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, userId)
        );
        if (projectMember != null && projectMember.getRole() == ProjectRole.PROJECT_ADMIN) {
            return;
        }

        WorkspaceMemberEntity workspaceMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId)
        );
        if (workspaceMember != null
                && (workspaceMember.getRole() == WorkspaceRole.OWNER
                || workspaceMember.getRole() == WorkspaceRole.ADMIN)) {
            return;
        }
        throw new BizException(CoreErrorCode.FORBIDDEN, "No permission to restore this project");
    }

    /**
     * Requires the user to be the workspace OWNER/ADMIN, OR a PROJECT_ADMIN of any project (active or
     * soft-deleted) in the workspace - so the original PROJECT_ADMIN of a deleted project can discover
     * it in the workspace trash, not just the workspace OWNER/ADMIN (plan §2.6, blocking issue #5).
     * The parent workspace must be active ({@code selectById} uses @TableLogic, so a soft-deleted
     * workspace resolves to null -> the trash is not surfaced; restore the workspace first).
     */
    public void requireProjectTrashViewer(UUID workspaceId, UUID userId) {
        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED,
                    "Workspace is deleted; restore the workspace first");
        }

        WorkspaceMemberEntity workspaceMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId)
        );
        if (workspaceMember != null
                && (workspaceMember.getRole() == WorkspaceRole.OWNER
                || workspaceMember.getRole() == WorkspaceRole.ADMIN)) {
            return;
        }
        // project_members rows are retained on soft-delete, so the PROJECT_ADMIN of a deleted project
        // is still counted here.
        if (projectMemberMapper.countProjectAdminsInWorkspace(workspaceId, userId) > 0) {
            return;
        }
        throw new BizException(CoreErrorCode.FORBIDDEN, "No permission to view project trash");
    }

    /**
     * Whether {@code userId} is an OWNER or ADMIN of the (active) workspace. Used by the project-trash
     * listing to decide scope: a workspace OWNER/ADMIN sees every deleted project in the workspace,
     * while a PROJECT_ADMIN (who is not a workspace OWNER/ADMIN) sees only the projects they
     * administer (plan §2.6 / blocking review issue #2 - no cross-project leak).
     */
    public boolean isWorkspaceAdminOrOwner(UUID workspaceId, UUID userId) {
        WorkspaceMemberEntity workspaceMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId));
        return workspaceMember != null
                && (workspaceMember.getRole() == WorkspaceRole.OWNER
                || workspaceMember.getRole() == WorkspaceRole.ADMIN);
    }
}
