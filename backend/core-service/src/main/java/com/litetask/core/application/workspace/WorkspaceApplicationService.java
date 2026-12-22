package com.litetask.core.application.workspace;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.retention.DeletedResourcePermissionService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.user.UserCandidateVO;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberVO;
import com.litetask.core.domain.workspace.WorkspaceWithRoleVO;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddWorkspaceMemberRequest;
import com.litetask.core.dto.request.CreateWorkspaceRequest;
import com.litetask.core.dto.request.UpdateWorkspaceRequest;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.UserCandidateResponse;
import com.litetask.core.dto.response.WorkspaceDetailResponse;
import com.litetask.core.dto.response.WorkspaceMemberResponse;
import com.litetask.core.dto.response.WorkspaceResponse;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserCandidateMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Use-case orchestration service for workspaces: creation, listing, detail, updates, the
 * soft-delete / restore / trash lifecycle (plan §2.2–§2.6), and workspace member management.
 *
 * <p>Deletion is a soft delete: the row is flagged deleted with a 30-day purge deadline
 * ({@link RetentionClock}), disappears from normal listings immediately, and stays restorable
 * from the trash; delete/restore/trash-viewing authorization is enforced here via
 * {@link DeletedResourcePermissionService} against the retained member rows. Because a
 * project's visibility requires an active parent workspace (see
 * {@link com.litetask.core.application.permission.PermissionServiceImpl#getProjectRoleInternal}),
 * deleting a workspace also revokes project access: on both delete and restore the
 * workspace-role cache for every workspace member and the project-role cache for every member
 * of every project under the workspace are evicted, so the caches cannot keep granting access
 * to a deleted scope or continue denying it after restore. Member-management operations
 * re-check the acting user's role directly and evict the affected user's workspace-role cache.
 */
@Service
public class WorkspaceApplicationService {

    private final WorkspaceMapper workspaceMapper;
    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final UserCandidateMapper userCandidateMapper;
    private final PermissionCache permissionCache;
    private final RetentionClock retentionClock;
    private final OutboxEventPublisher outboxEventPublisher;
    private final DeletedResourcePermissionService deletedResourcePermissionService;

    public WorkspaceApplicationService(WorkspaceMapper workspaceMapper,
                                       WorkspaceMemberMapper workspaceMemberMapper,
                                       ProjectMapper projectMapper,
                                       ProjectMemberMapper projectMemberMapper,
                                       UserCandidateMapper userCandidateMapper,
                                       PermissionCache permissionCache,
                                       RetentionClock retentionClock,
                                       OutboxEventPublisher outboxEventPublisher,
                                       DeletedResourcePermissionService deletedResourcePermissionService) {
        this.workspaceMapper = workspaceMapper;
        this.workspaceMemberMapper = workspaceMemberMapper;
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.userCandidateMapper = userCandidateMapper;
        this.permissionCache = permissionCache;
        this.retentionClock = retentionClock;
        this.outboxEventPublisher = outboxEventPublisher;
        this.deletedResourcePermissionService = deletedResourcePermissionService;
    }

    /**
     * Creates a workspace owned by the current user and registers them as its
     * {@link WorkspaceRole#OWNER}.
     *
     * @param request creation payload (name, description, icon)
     * @return the created workspace with the owner role
     */
    @Transactional
    public WorkspaceResponse createWorkspace(CreateWorkspaceRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();

        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setId(UUID.randomUUID());
        workspace.setName(request.name());
        workspace.setDescription(request.description());
        workspace.setOwnerId(currentUserId);
        workspace.setIconFileId(request.iconFileId());
        workspace.setDeleted(false);
        workspaceMapper.insert(workspace);

        WorkspaceMemberEntity member = new WorkspaceMemberEntity();
        member.setId(UUID.randomUUID());
        member.setWorkspaceId(workspace.getId());
        member.setUserId(currentUserId);
        member.setRole(WorkspaceRole.OWNER);
        workspaceMemberMapper.insert(member);

        permissionCache.evictWorkspaceRole(workspace.getId(), currentUserId);

        return toResponse(workspace, WorkspaceRole.OWNER.name());
    }

    /**
     * Pages the current user's workspaces with their role in each, optionally filtered by
     * keyword.
     *
     * @param page    1-based page number
     * @param size    page size
     * @param keyword optional name/description keyword filter
     * @return paged workspace list
     */
    public PageResult<WorkspaceResponse> listWorkspaces(int page, int size, String keyword) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        Page<WorkspaceWithRoleVO> pageParam = new Page<>(page, size);
        List<WorkspaceWithRoleVO> list = workspaceMapper.selectUserWorkspaces(pageParam, currentUserId, keyword);

        List<WorkspaceResponse> items = list.stream()
                .map(vo -> {
                    String iconUrl = vo.getIconFileId() != null ? "/api/v1/files/download/" + vo.getIconFileId() : null;
                    return new WorkspaceResponse(
                            vo.getId(),
                            vo.getName(),
                            vo.getDescription(),
                            vo.getUserRole(),
                            vo.getUserRole(),
                            vo.getIconFileId(),
                            iconUrl,
                            vo.getCreatedAt()
                    );
                })
                .collect(Collectors.toList());

        return PageResult.of(items, page, size, pageParam.getTotal());
    }

    /**
     * Returns full detail of {@code workspaceId}: base fields, the current user's role (or
     * null when they are not a member), member count, and project count.
     *
     * @param workspaceId workspace to read
     * @return the workspace detail
     * @throws com.litetask.common.core.exception.BizException {@code WORKSPACE_NOT_FOUND} when
     *                                                         the workspace does not exist
     */
    public WorkspaceDetailResponse getWorkspaceDetail(UUID workspaceId) {
        UUID currentUserId = UserContextHolder.get().getUserId();

        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.WORKSPACE_NOT_FOUND);
        }

        WorkspaceMemberEntity userMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, currentUserId)
        );
        String roleStr = userMember != null ? userMember.getRole().name() : null;

        Long memberCount = workspaceMemberMapper.selectCount(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
        );

        Long projectCount = projectMapper.selectCount(
                Wrappers.<ProjectEntity>lambdaQuery()
                        .eq(ProjectEntity::getWorkspaceId, workspaceId)
        );

        return new WorkspaceDetailResponse(
                workspace.getId(),
                workspace.getName(),
                workspace.getDescription(),
                workspace.getOwnerId(),
                roleStr,
                workspace.getIconFileId(),
                memberCount.intValue(),
                projectCount.intValue(),
                workspace.getCreatedAt(),
                workspace.getUpdatedAt()
        );
    }

    /**
     * Applies the non-null fields of {@code request} (name, description, icon) to the
     * workspace and returns the refreshed detail.
     *
     * @param workspaceId workspace to update
     * @param request     patch payload (null fields are left untouched)
     * @return the updated workspace detail
     * @throws com.litetask.common.core.exception.BizException {@code WORKSPACE_NOT_FOUND} when
     *                                                         the workspace does not exist
     */
    @Transactional
    public WorkspaceDetailResponse updateWorkspace(UUID workspaceId, UpdateWorkspaceRequest request) {
        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.WORKSPACE_NOT_FOUND);
        }

        if (request.name() != null && !request.name().trim().isEmpty()) {
            workspace.setName(request.name().trim());
        }
        if (request.description() != null) {
            workspace.setDescription(request.description());
        }
        if (request.iconFileId() != null) {
            workspace.setIconFileId(request.iconFileId());
        }

        workspaceMapper.updateById(workspace);
        return getWorkspaceDetail(workspaceId);
    }

    /**
     * Soft-deletes the workspace: it disappears from normal listings immediately and becomes
     * restorable from the trash for 30 days (plan §2.2). Idempotent - a repeat delete (workspace
     * already soft-deleted) returns without refreshing {@code deleted_at}, extending
     * {@code purge_after}, or re-publishing events. Authorization (OWNER) is checked here, not in the
     * controller, so a repeat delete does not 403 on the already-deleted row (matching Issue).
     *
     * <p>Evicts the workspace role cache for every workspace member AND the project role cache for
     * every member of every project under the workspace: once the workspace is soft-deleted,
     * {@link com.litetask.core.application.permission.PermissionServiceImpl#getProjectRoleInternal}
     * denies access (parent workspace inactive), but a stale project-role cache hit would still
     * grant - the eviction closes that bypass.
     */
    @Transactional
    public void deleteWorkspace(UUID workspaceId) {
        CurrentUser currentUser = getCurrentUser();
        // Lock the ACTIVE row; null = already soft-deleted (or missing) -> idempotent no-op.
        WorkspaceEntity workspace = workspaceMapper.selectActiveByIdForUpdate(workspaceId);
        if (workspace == null) {
            return;
        }

        requireWorkspaceOwner(workspaceId, currentUser.getUserId());

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int updated = workspaceMapper.softDeleteById(workspaceId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            // Lost a delete race (another tx soft-deleted it first); nothing to publish.
            return;
        }

        evictWorkspaceAndProjectCaches(workspaceId);

        ResourceLifecycleEventPayload payload = workspaceLifecyclePayload(
                workspace, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter);
        outboxEventPublisher.publishEvent("workspace.deleted", payload);
        outboxEventPublisher.publishEvent("rag.workspace.delete_scope", payload);
    }

    /**
     * Restores a soft-deleted workspace within its 30-day window (plan §2.3). Workspace is a
     * top-level aggregate, so there is no parent to validate; permission is the original OWNER
     * (verified against the retained {@code workspace_members} row, since the normal
     * {@code PermissionService} cannot resolve a deleted workspace). Re-evicts the same caches as
     * delete so project roles re-resolve to granted once the workspace is active again.
     */
    @Transactional
    public WorkspaceDetailResponse restoreWorkspace(UUID workspaceId) {
        CurrentUser currentUser = getCurrentUser();
        WorkspaceEntity workspace = workspaceMapper.selectDeletedByIdForUpdate(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.WORKSPACE_NOT_FOUND, "Workspace not found in trash");
        }

        if (!retentionClock.isRestorable(workspace.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        deletedResourcePermissionService.requireWorkspaceOwnerRestorer(workspaceId, currentUser.getUserId());

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = workspaceMapper.restoreById(workspaceId, now, updatedAt);
        if (restored == 0) {
            // Race: the purge deadline elapsed between the service-level check and this write.
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        evictWorkspaceAndProjectCaches(workspaceId);

        ResourceLifecycleEventPayload payload = workspaceLifecyclePayload(
                workspace, currentUser.getUserId(), "RESTORED", null, null);
        outboxEventPublisher.publishEvent("workspace.restored", payload);
        outboxEventPublisher.publishEvent("rag.workspace.reindex_scope", payload);

        return getWorkspaceDetail(workspaceId);
    }

    /**
     * Lists the soft-deleted workspaces the current user OWNS (the trash list), newest-deleted first.
     * The query is scoped to the user's retained OWNER {@code workspace_members} rows, so a non-owner
     * never sees another workspace's deleted entry.
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listWorkspaceTrash(int page, int size) {
        CurrentUser currentUser = getCurrentUser();
        Page<WorkspaceEntity> pageParam = new Page<>(page, size);
        IPage<WorkspaceEntity> trashPage = workspaceMapper.selectTrashPageForOwner(pageParam, currentUser.getUserId());

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(ws -> {
            long remainingSeconds = ws.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, ws.getPurgeAfter()).toSeconds());
            boolean restorable = ws.getPurgeAfter() != null && retentionClock.isRestorable(ws.getPurgeAfter());
            return new TrashItemResponse(
                    "WORKSPACE",
                    ws.getId(),
                    ws.getName(),
                    ws.getId(),
                    null,
                    null,
                    ws.getDeletedBy(),
                    ws.getDeletedAt(),
                    ws.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    // --- Workspace Members Management ---

    /**
     * Pages the members of {@code workspaceId}, optionally filtered by keyword.
     *
     * @param workspaceId workspace whose members to list
     * @param page        1-based page number
     * @param size        page size
     * @param keyword     optional name/email keyword filter
     * @return paged member list
     */
    public PageResult<WorkspaceMemberResponse> listWorkspaceMembers(UUID workspaceId, int page, int size, String keyword) {
        Page<WorkspaceMemberVO> pageParam = new Page<>(page, size);
        List<WorkspaceMemberVO> list = workspaceMapper.selectWorkspaceMembers(pageParam, workspaceId, keyword);

        List<WorkspaceMemberResponse> items = list.stream()
                .map(vo -> {
                    String avatarUrl = vo.getAvatarFileId() != null ? "/api/v1/files/download/" + vo.getAvatarFileId() : null;
                    return new WorkspaceMemberResponse(
                            vo.getId(),
                            vo.getWorkspaceId(),
                            vo.getUserId(),
                            vo.getEmail(),
                            vo.getDisplayName(),
                            avatarUrl,
                            vo.getRole(),
                            vo.getJoinedAt()
                    );
                })
                .collect(Collectors.toList());

        return PageResult.of(items, page, size, pageParam.getTotal());
    }

    /**
     * Pages users who are candidates for joining {@code workspaceId} (registered users not
     * already workspace members), optionally filtered by keyword.
     *
     * @param workspaceId workspace to find candidates for
     * @param page        1-based page number
     * @param size        page size
     * @param keyword     optional name/email keyword filter
     * @return paged candidate list
     * @throws com.litetask.common.core.exception.BizException {@code WORKSPACE_NOT_FOUND} when
     *                                                         the workspace does not exist
     */
    public PageResult<UserCandidateResponse> listWorkspaceMemberCandidates(UUID workspaceId, int page, int size, String keyword) {
        WorkspaceEntity workspace = workspaceMapper.selectById(workspaceId);
        if (workspace == null) {
            throw new BizException(CoreErrorCode.WORKSPACE_NOT_FOUND);
        }

        Page<UserCandidateVO> pageParam = new Page<>(page, size);
        List<UserCandidateVO> list = userCandidateMapper.selectWorkspaceMemberCandidates(pageParam, workspaceId, keyword);

        List<UserCandidateResponse> items = list.stream()
                .map(vo -> {
                    String avatarUrl = vo.getAvatarFileId() != null ? "/api/v1/files/download/" + vo.getAvatarFileId() : null;
                    return new UserCandidateResponse(
                            vo.getUserId(),
                            vo.getEmail(),
                            vo.getDisplayName(),
                            vo.getAvatarFileId(),
                            avatarUrl,
                            vo.getStatus()
                    );
                })
                .collect(Collectors.toList());

        return PageResult.of(items, page, size, pageParam.getTotal());
    }

    /**
     * Adds a user (by id or by email) to {@code workspaceId} with the requested role (default
     * {@link WorkspaceRole#MEMBER}). The acting user must already be a member, only an OWNER may
     * assign the OWNER role, and the target must not already be a member. The added user's
     * workspace-role cache entry is evicted.
     *
     * @param workspaceId workspace to add to
     * @param request     target user id or email, and desired role
     * @return the newly created member
     * @throws com.litetask.common.core.exception.BizException {@code FORBIDDEN} when the acting
     *                                                         user is not a member or cannot
     *                                                         assign the requested role,
     *                                                         {@code RESOURCE_NOT_FOUND} when
     *                                                         the target user cannot be
     *                                                         resolved, or
     *                                                         {@code MEMBER_ALREADY_EXISTS}
     */
    @Transactional
    public WorkspaceMemberResponse addWorkspaceMember(UUID workspaceId, AddWorkspaceMemberRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        WorkspaceMemberEntity currentUserMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, currentUserId)
        );

        if (currentUserMember == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN);
        }

        WorkspaceRole requestedRole = request.role() != null ? request.role() : WorkspaceRole.MEMBER;
        if (requestedRole == WorkspaceRole.OWNER && currentUserMember.getRole() != WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only Owners can assign Owner role");
        }

        UUID targetUserId = request.userId();
        if (targetUserId == null && request.email() != null && !request.email().trim().isEmpty()) {
            targetUserId = workspaceMemberMapper.findUserIdByEmail(request.email().trim().toLowerCase());
        }

        if (targetUserId == null) {
            throw new BizException(CoreErrorCode.RESOURCE_NOT_FOUND, "User not found");
        }

        WorkspaceMemberEntity existing = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, targetUserId)
        );
        if (existing != null) {
            throw new BizException(CoreErrorCode.MEMBER_ALREADY_EXISTS, "User is already a member of this workspace");
        }

        WorkspaceMemberEntity member = new WorkspaceMemberEntity();
        member.setId(UUID.randomUUID());
        member.setWorkspaceId(workspaceId);
        member.setUserId(targetUserId);
        member.setRole(requestedRole);
        workspaceMemberMapper.insert(member);

        permissionCache.evictWorkspaceRole(workspaceId, targetUserId);

        return getWorkspaceMemberResponse(member.getId());
    }

    /**
     * Reassigns a workspace member's role. The acting user must be a member; an ADMIN cannot
     * modify an OWNER, and only an OWNER can promote a member to OWNER or modify another OWNER.
     * The affected user's workspace-role cache entry is evicted.
     *
     * @param workspaceId workspace the member belongs to
     * @param memberId    membership row to update
     * @param newRole     role to assign
     * @return the updated member
     * @throws com.litetask.common.core.exception.BizException {@code MEMBER_NOT_FOUND} when the
     *                                                         membership does not exist or does
     *                                                         not belong to
     *                                                         {@code workspaceId}, or
     *                                                         {@code FORBIDDEN} when the acting
     *                                                         user lacks the required role
     */
    @Transactional
    public WorkspaceMemberResponse updateWorkspaceMemberRole(UUID workspaceId, UUID memberId, WorkspaceRole newRole) {
        WorkspaceMemberEntity member = workspaceMemberMapper.selectById(memberId);
        if (member == null || !member.getWorkspaceId().equals(workspaceId)) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        UUID currentUserId = UserContextHolder.get().getUserId();
        WorkspaceMemberEntity currentUserMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, currentUserId)
        );

        if (currentUserMember == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN);
        }

        // ADMIN cannot modify OWNER
        if (currentUserMember.getRole() == WorkspaceRole.ADMIN && member.getRole() == WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Admin cannot modify Owner role");
        }

        // Only OWNER can promote someone to OWNER, or modify another OWNER
        if (newRole == WorkspaceRole.OWNER && currentUserMember.getRole() != WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only Owners can assign Owner role");
        }

        member.setRole(newRole);
        workspaceMemberMapper.updateById(member);

        permissionCache.evictWorkspaceRole(workspaceId, member.getUserId());

        return getWorkspaceMemberResponse(memberId);
    }

    /**
     * Removes a member from {@code workspaceId}. The acting user must be a member; an ADMIN
     * cannot remove an OWNER, and the last OWNER of a workspace cannot be removed. The removed
     * user's workspace-role cache entry is evicted.
     *
     * @param workspaceId workspace the member belongs to
     * @param memberId    membership row to remove
     * @throws com.litetask.common.core.exception.BizException {@code MEMBER_NOT_FOUND} when the
     *                                                         membership does not exist or does
     *                                                         not belong to
     *                                                         {@code workspaceId},
     *                                                         {@code FORBIDDEN} when the acting
     *                                                         user lacks the required role, or
     *                                                         {@code BAD_REQUEST} when removing
     *                                                         the last OWNER
     */
    @Transactional
    public void removeWorkspaceMember(UUID workspaceId, UUID memberId) {
        WorkspaceMemberEntity member = workspaceMemberMapper.selectById(memberId);
        if (member == null || !member.getWorkspaceId().equals(workspaceId)) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        UUID currentUserId = UserContextHolder.get().getUserId();
        WorkspaceMemberEntity currentUserMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, currentUserId)
        );

        if (currentUserMember == null) {
            throw new BizException(CoreErrorCode.FORBIDDEN);
        }

        if (currentUserMember.getRole() == WorkspaceRole.ADMIN && member.getRole() == WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Admin cannot remove Owner");
        }

        // Cannot remove the last OWNER
        if (member.getRole() == WorkspaceRole.OWNER) {
            Long ownerCount = workspaceMemberMapper.selectCount(
                    Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                            .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                            .eq(WorkspaceMemberEntity::getRole, WorkspaceRole.OWNER)
            );
            if (ownerCount <= 1) {
                throw new BizException(CoreErrorCode.BAD_REQUEST, "Cannot remove the last Owner of the workspace");
            }
        }

        workspaceMemberMapper.deleteById(memberId);
        permissionCache.evictWorkspaceRole(workspaceId, member.getUserId());
    }

    // --- retention helpers ---

    private void requireWorkspaceOwner(UUID workspaceId, UUID userId) {
        WorkspaceMemberEntity member = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
                        .eq(WorkspaceMemberEntity::getUserId, userId)
        );
        if (member == null || member.getRole() != WorkspaceRole.OWNER) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only the workspace owner can perform this action");
        }
    }

    /**
     * Evicts the workspace role cache for every workspace member and the project role cache for every
     * member of every active project under the workspace. Called on both delete and restore.
     */
    private void evictWorkspaceAndProjectCaches(UUID workspaceId) {
        List<WorkspaceMemberEntity> members = workspaceMemberMapper.selectList(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, workspaceId)
        );
        for (WorkspaceMemberEntity m : members) {
            permissionCache.evictWorkspaceRole(workspaceId, m.getUserId());
        }

        List<ProjectEntity> projects = projectMapper.selectList(
                Wrappers.<ProjectEntity>lambdaQuery().eq(ProjectEntity::getWorkspaceId, workspaceId)
        );
        for (ProjectEntity p : projects) {
            List<ProjectMemberEntity> projectMembers = projectMemberMapper.selectList(
                    Wrappers.<ProjectMemberEntity>lambdaQuery().eq(ProjectMemberEntity::getProjectId, p.getId())
            );
            for (ProjectMemberEntity pm : projectMembers) {
                permissionCache.evictProjectRole(p.getId(), pm.getUserId());
            }
        }
    }

    /**
     * Builds the unified lifecycle payload for a workspace delete/restore. {@code lifecycleVersion}
     * is the post-operation value (the SQL bumps it by 1). Workspace is top-level, so
     * {@code workspaceId = resourceId} and {@code projectId / parentId = null}.
     */
    private ResourceLifecycleEventPayload workspaceLifecyclePayload(WorkspaceEntity workspace, UUID actorId,
                                                                    String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "Workspace",
                workspace.getId(),
                workspace.getId(),
                null,
                null,
                actorId,
                operation,
                workspace.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    private WorkspaceMemberResponse getWorkspaceMemberResponse(UUID memberId) {
        WorkspaceMemberVO vo = workspaceMapper.selectWorkspaceMemberById(memberId);
        if (vo == null) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        String avatarUrl = vo.getAvatarFileId() != null ? "/api/v1/files/download/" + vo.getAvatarFileId() : null;
        return new WorkspaceMemberResponse(
                vo.getId(),
                vo.getWorkspaceId(),
                vo.getUserId(),
                vo.getEmail(),
                vo.getDisplayName(),
                avatarUrl,
                vo.getRole(),
                vo.getJoinedAt()
        );
    }

    private WorkspaceResponse toResponse(WorkspaceEntity workspace, String role) {
        String iconUrl = workspace.getIconFileId() != null ? "/api/v1/files/download/" + workspace.getIconFileId() : null;
        return new WorkspaceResponse(
                workspace.getId(),
                workspace.getName(),
                workspace.getDescription(),
                role,
                role,
                workspace.getIconFileId(),
                iconUrl,
                workspace.getCreatedAt()
        );
    }

    private CurrentUser getCurrentUser() {
        CurrentUser currentUser = UserContextHolder.get();
        if (currentUser == null || currentUser.getUserId() == null) {
            throw new BizException(CoreErrorCode.UNAUTHORIZED);
        }
        return currentUser;
    }
}
