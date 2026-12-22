package com.litetask.core.application.project;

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
import com.litetask.core.domain.issue.IssueEntity;
import com.litetask.core.domain.issue.IssueStateEntity;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.project.ProjectMemberVO;
import com.litetask.core.domain.project.ProjectWithRoleVO;
import com.litetask.core.domain.user.UserCandidateVO;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddProjectMemberRequest;
import com.litetask.core.dto.request.CreateProjectRequest;
import com.litetask.core.dto.request.UpdateProjectRequest;
import com.litetask.core.dto.response.IssueStateResponse;
import com.litetask.core.dto.response.ProjectDetailResponse;
import com.litetask.core.dto.response.ProjectMemberResponse;
import com.litetask.core.dto.response.ProjectResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.UserCandidateResponse;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mapper.IssueStateMapper;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserCandidateMapper;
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
 * Use-case orchestration service for projects: creation, listing, detail, updates, the
 * soft-delete / restore / trash lifecycle (plan §2.2–§2.6), and project member management.
 *
 * <p>Deletion is a soft delete: the row is flagged deleted with a 30-day purge deadline
 * ({@link RetentionClock}), disappears from normal listings immediately, and stays restorable
 * from the trash; delete/restore/trash-viewing authorization is enforced here via
 * {@link DeletedResourcePermissionService} against the retained member rows (the normal
 * {@code PermissionService} cannot resolve a soft-deleted project). Membership mutations and
 * delete/restore evict the affected project-role entries in {@link PermissionCache} so
 * authorization re-resolves from the DB. The acting user id is read from
 * {@link UserContextHolder}.
 */
@Service
public class ProjectApplicationService {

    private final ProjectMapper projectMapper;
    private final ProjectMemberMapper projectMemberMapper;
    private final WorkspaceMemberMapper workspaceMemberMapper;
    private final UserCandidateMapper userCandidateMapper;
    private final IssueMapper issueMapper;
    private final IssueStateMapper issueStateMapper;
    private final PermissionCache permissionCache;
    private final RetentionClock retentionClock;
    private final OutboxEventPublisher outboxEventPublisher;
    private final DeletedResourcePermissionService deletedResourcePermissionService;

    public ProjectApplicationService(ProjectMapper projectMapper,
                                     ProjectMemberMapper projectMemberMapper,
                                     WorkspaceMemberMapper workspaceMemberMapper,
                                     UserCandidateMapper userCandidateMapper,
                                     IssueMapper issueMapper,
                                     IssueStateMapper issueStateMapper,
                                     PermissionCache permissionCache,
                                     RetentionClock retentionClock,
                                     OutboxEventPublisher outboxEventPublisher,
                                     DeletedResourcePermissionService deletedResourcePermissionService) {
        this.projectMapper = projectMapper;
        this.projectMemberMapper = projectMemberMapper;
        this.workspaceMemberMapper = workspaceMemberMapper;
        this.userCandidateMapper = userCandidateMapper;
        this.issueMapper = issueMapper;
        this.issueStateMapper = issueStateMapper;
        this.permissionCache = permissionCache;
        this.retentionClock = retentionClock;
        this.outboxEventPublisher = outboxEventPublisher;
        this.deletedResourcePermissionService = deletedResourcePermissionService;
    }

    /**
     * Creates a project inside {@code workspaceId}: validates identifier uniqueness in the
     * workspace, inserts the project with status {@code ACTIVE}, registers the current user as
     * its {@link ProjectRole#PROJECT_ADMIN}, seeds the default issue states, and returns the
     * new project.
     *
     * @param workspaceId parent workspace id
     * @param request     creation payload (identifier, name, description, icon)
     * @return the created project with the creator's role
     * @throws com.litetask.common.core.exception.BizException {@code PROJECT_IDENTIFIER_DUPLICATE}
     *                                                         when the identifier is already
     *                                                         used in the workspace
     */
    @Transactional
    public ProjectResponse createProject(UUID workspaceId, CreateProjectRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();

        // Validate identifier uniqueness in workspace
        String identifier = request.identifier().trim().toUpperCase();
        Long dupCount = projectMapper.selectCount(
                Wrappers.<ProjectEntity>lambdaQuery()
                        .eq(ProjectEntity::getWorkspaceId, workspaceId)
                        .eq(ProjectEntity::getIdentifier, identifier)
        );
        if (dupCount > 0) {
            throw new BizException(CoreErrorCode.PROJECT_IDENTIFIER_DUPLICATE);
        }

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setWorkspaceId(workspaceId);
        project.setName(request.name().trim());
        project.setIdentifier(identifier);
        project.setDescription(request.description());
        project.setStatus("ACTIVE");
        project.setIconFileId(request.iconFileId());
        project.setIssueNumberCounter(0);
        project.setDeleted(false);
        projectMapper.insert(project);

        // Add creator as PROJECT_ADMIN
        ProjectMemberEntity member = new ProjectMemberEntity();
        member.setId(UUID.randomUUID());
        member.setProjectId(project.getId());
        member.setUserId(currentUserId);
        member.setRole(ProjectRole.PROJECT_ADMIN);
        projectMemberMapper.insert(member);

        // Initialize default states
        initializeDefaultStates(project.getId());

        permissionCache.evictProjectRole(project.getId(), currentUserId);

        return toResponse(project, ProjectRole.PROJECT_ADMIN.name(), true);
    }

    private void initializeDefaultStates(UUID projectId) {
        createState(projectId, "TODO", "BACKLOG", "#8A8F98", 1000, true);
        createState(projectId, "IN_PROGRESS", "STARTED", "#2F80ED", 2000, false);
        createState(projectId, "DONE", "COMPLETED", "#27AE60", 3000, false);
        createState(projectId, "CANCELLED", "CANCELLED", "#EB5757", 4000, false);
    }

    private void createState(UUID projectId, String name, String category, String color, int sort, boolean isDefault) {
        IssueStateEntity state = new IssueStateEntity();
        state.setId(UUID.randomUUID());
        state.setProjectId(projectId);
        state.setName(name);
        state.setCategory(category);
        state.setColor(color);
        state.setSortOrder(sort);
        state.setIsDefault(isDefault);
        issueStateMapper.insert(state);
    }

    /**
     * Pages the current user's projects within {@code workspaceId}, optionally filtered by
     * keyword and status. Each item carries the current user's role in that project.
     *
     * @param workspaceId workspace to list projects from
     * @param page        1-based page number
     * @param size        page size
     * @param keyword     optional name/identifier keyword filter
     * @param status      optional project status filter
     * @return paged project list
     */
    public PageResult<ProjectResponse> listProjects(UUID workspaceId, int page, int size, String keyword, String status) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        Page<ProjectWithRoleVO> pageParam = new Page<>(page, size);
        List<ProjectWithRoleVO> list = projectMapper.selectWorkspaceProjects(pageParam, workspaceId, currentUserId, keyword, status);

        List<ProjectResponse> items = list.stream()
                .map(vo -> new ProjectResponse(
                        vo.getId(),
                        vo.getWorkspaceId(),
                        vo.getName(),
                        vo.getIdentifier(),
                        vo.getDescription(),
                        vo.getStatus(),
                        vo.getUserRole(),
                        false,
                        vo.getCreatedAt()
                ))
                .collect(Collectors.toList());

        return PageResult.of(items, page, size, pageParam.getTotal());
    }

    /**
     * Returns full detail of {@code projectId}: base fields, the current user's role (or null
     * when they are not a member), member count, and non-deleted issue count.
     *
     * @param projectId project to read
     * @return the project detail
     * @throws com.litetask.common.core.exception.BizException {@code PROJECT_NOT_FOUND} when the
     *                                                         project does not exist
     */
    public ProjectDetailResponse getProjectDetail(UUID projectId) {
        UUID currentUserId = UserContextHolder.get().getUserId();

        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        ProjectMemberEntity userMember = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, currentUserId)
        );
        String roleStr = userMember != null ? userMember.getRole().name() : null;

        Long memberCount = projectMemberMapper.selectCount(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
        );

        Long issueCount = issueMapper.selectCount(
                Wrappers.<IssueEntity>lambdaQuery()
                        .eq(IssueEntity::getProjectId, projectId)
                        .eq(IssueEntity::getDeleted, false)
        );

        return new ProjectDetailResponse(
                project.getId(),
                project.getWorkspaceId(),
                project.getName(),
                project.getIdentifier(),
                project.getDescription(),
                project.getStatus(),
                roleStr,
                project.getIconFileId(),
                memberCount.intValue(),
                issueCount.intValue(),
                project.getCreatedAt(),
                project.getUpdatedAt()
        );
    }

    /**
     * Applies the non-null fields of {@code request} (name, description, status, icon) to the
     * project and returns the refreshed detail.
     *
     * @param projectId project to update
     * @param request   patch payload (null fields are left untouched)
     * @return the updated project detail
     * @throws com.litetask.common.core.exception.BizException {@code PROJECT_NOT_FOUND} when the
     *                                                         project does not exist
     */
    @Transactional
    public ProjectDetailResponse updateProject(UUID projectId, UpdateProjectRequest request) {
        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        if (request.name() != null && !request.name().trim().isEmpty()) {
            project.setName(request.name().trim());
        }
        if (request.description() != null) {
            project.setDescription(request.description());
        }
        if (request.status() != null && !request.status().trim().isEmpty()) {
            project.setStatus(request.status().trim());
        }
        if (request.iconFileId() != null) {
            project.setIconFileId(request.iconFileId());
        }

        projectMapper.updateById(project);
        return getProjectDetail(projectId);
    }

    /**
     * Soft-deletes the project: it disappears from normal listings immediately and becomes restorable
     * from the trash for 30 days (plan §2.2). Idempotent - a repeat delete returns without refreshing
     * {@code deleted_at}, extending {@code purge_after}, or re-publishing events. Authorization
     * (PROJECT_ADMIN) is checked here, not in the controller, so a repeat delete does not 403 on the
     * already-deleted row (matching Issue). The parent-workspace-active check is enforced by
     * {@link com.litetask.core.application.permission.PermissionServiceImpl#getProjectRoleInternal}
     * via the controller's PROJECT_ADMIN requirement for the active case; a project under a deleted
     * workspace cannot reach this path.
     */
    @Transactional
    public void deleteProject(UUID projectId) {
        CurrentUser currentUser = getCurrentUser();
        ProjectEntity project = projectMapper.selectActiveByIdForUpdate(projectId);
        if (project == null) {
            return;
        }

        requireProjectAdmin(projectId, currentUser.getUserId());

        Instant deletedAt = retentionClock.now();
        Instant purgeAfter = retentionClock.purgeAfter(deletedAt);
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int updated = projectMapper.softDeleteById(projectId, currentUser.getUserId(), deletedAt, purgeAfter, updatedAt);
        if (updated == 0) {
            return;
        }

        evictProjectMemberCaches(projectId);

        ResourceLifecycleEventPayload payload = projectLifecyclePayload(
                project, currentUser.getUserId(), "DELETED", deletedAt, purgeAfter);
        outboxEventPublisher.publishEvent("project.deleted", payload);
        outboxEventPublisher.publishEvent("rag.project.delete_scope", payload);
    }

    /**
     * Restores a soft-deleted project within its 30-day window (plan §2.3). Permission is the
     * project's PROJECT_ADMIN or the parent workspace's OWNER/ADMIN, and the parent workspace must
     * still be active (else {@code PARENT_RESOURCE_DELETED} - restore the workspace first); both are
     * enforced by {@link DeletedResourcePermissionService#requireProjectRestorer}, which checks the
     * retained member rows (the project itself is soft-deleted, so the normal
     * {@code PermissionService} cannot resolve it).
     */
    @Transactional
    public ProjectDetailResponse restoreProject(UUID projectId) {
        CurrentUser currentUser = getCurrentUser();
        ProjectEntity project = projectMapper.selectDeletedByIdForUpdate(projectId);
        if (project == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND, "Project not found in trash");
        }

        if (!retentionClock.isRestorable(project.getPurgeAfter())) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        deletedResourcePermissionService.requireProjectRestorer(
                projectId, project.getWorkspaceId(), currentUser.getUserId());

        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        int restored = projectMapper.restoreById(projectId, now, updatedAt);
        if (restored == 0) {
            throw new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED);
        }

        evictProjectMemberCaches(projectId);

        ResourceLifecycleEventPayload payload = projectLifecyclePayload(
                project, currentUser.getUserId(), "RESTORED", null, null);
        outboxEventPublisher.publishEvent("project.restored", payload);
        outboxEventPublisher.publishEvent("rag.project.reindex_scope", payload);

        return getProjectDetail(projectId);
    }

    /**
     * Lists the soft-deleted projects of one workspace (the trash list), newest-deleted first. Plan
     * §2.6 (blocking issue #5): the workspace OWNER/ADMIN OR the original PROJECT_ADMIN (of any
     * project in the workspace) may view - so a PROJECT_ADMIN can discover their own deleted project.
     * The parent workspace must be active (a deleted workspace's project trash is not surfaced -
     * restore the workspace first).
     */
    @Transactional(readOnly = true)
    public PageResult<TrashItemResponse> listProjectTrash(UUID workspaceId, int page, int size) {
        UUID userId = UserContextHolder.get().getUserId();
        deletedResourcePermissionService.requireProjectTrashViewer(workspaceId, userId);

        // Scope the list (plan §2.6 / blocking review issue #2): a workspace OWNER/ADMIN sees every
        // deleted project in the workspace; a PROJECT_ADMIN (not a workspace OWNER/ADMIN) sees ONLY
        // the projects they administer - no cross-project leak.
        boolean seeAll = deletedResourcePermissionService.isWorkspaceAdminOrOwner(workspaceId, userId);
        Page<ProjectEntity> pageParam = new Page<>(page, size);
        IPage<ProjectEntity> trashPage = seeAll
                ? projectMapper.selectTrashPage(pageParam, workspaceId)
                : projectMapper.selectTrashPageForProjectAdmin(pageParam, workspaceId, userId);

        Instant now = retentionClock.now();
        List<TrashItemResponse> items = trashPage.getRecords().stream().map(proj -> {
            long remainingSeconds = proj.getPurgeAfter() == null
                    ? 0L
                    : Math.max(0L, Duration.between(now, proj.getPurgeAfter()).toSeconds());
            boolean restorable = proj.getPurgeAfter() != null && retentionClock.isRestorable(proj.getPurgeAfter());
            return new TrashItemResponse(
                    "PROJECT",
                    proj.getId(),
                    proj.getName(),
                    proj.getWorkspaceId(),
                    proj.getId(),
                    proj.getWorkspaceId(),
                    proj.getDeletedBy(),
                    proj.getDeletedAt(),
                    proj.getPurgeAfter(),
                    remainingSeconds,
                    restorable
            );
        }).toList();

        return PageResult.of(items, page, size, trashPage.getTotal());
    }

    // --- Project Members Management ---

    /**
     * Pages the members of {@code projectId}, optionally filtered by keyword.
     *
     * @param projectId project whose members to list
     * @param page      1-based page number
     * @param size      page size
     * @param keyword   optional name/email keyword filter
     * @return paged member list
     */
    public PageResult<ProjectMemberResponse> listProjectMembers(UUID projectId, int page, int size, String keyword) {
        Page<ProjectMemberVO> pageParam = new Page<>(page, size);
        List<ProjectMemberVO> list = projectMapper.selectProjectMembers(pageParam, projectId, keyword);

        List<ProjectMemberResponse> items = list.stream()
                .map(vo -> new ProjectMemberResponse(
                        vo.getId(),
                        vo.getProjectId(),
                        vo.getUserId(),
                        vo.getEmail(),
                        vo.getDisplayName(),
                        vo.getRole(),
                        vo.getJoinedAt()
                ))
                .collect(Collectors.toList());

        return PageResult.of(items, page, size, pageParam.getTotal());
    }

    /**
     * Pages users who are candidates for joining {@code projectId} (workspace members not
     * already in the project), optionally filtered by keyword.
     *
     * @param projectId project to find candidates for
     * @param page      1-based page number
     * @param size      page size
     * @param keyword   optional name/email keyword filter
     * @return paged candidate list
     * @throws com.litetask.common.core.exception.BizException {@code PROJECT_NOT_FOUND} when the
     *                                                         project does not exist
     */
    public PageResult<UserCandidateResponse> listProjectMemberCandidates(UUID projectId, int page, int size, String keyword) {
        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        Page<UserCandidateVO> pageParam = new Page<>(page, size);
        List<UserCandidateVO> list = userCandidateMapper.selectProjectMemberCandidates(pageParam, projectId, keyword);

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
     * Adds a user to {@code projectId} with the requested role (default
     * {@link ProjectRole#VIEWER}). The target must already be a member of the parent workspace
     * and must not already be a project member. The added user's project-role cache entry is
     * evicted.
     *
     * @param projectId project to add to
     * @param request   target user id and desired role
     * @return the newly created member
     * @throws com.litetask.common.core.exception.BizException {@code PROJECT_NOT_FOUND},
     *                                                         {@code BAD_REQUEST} when the
     *                                                         target is not a workspace member,
     *                                                         or {@code MEMBER_ALREADY_EXISTS}
     */
    @Transactional
    public ProjectMemberResponse addProjectMember(UUID projectId, AddProjectMemberRequest request) {
        ProjectEntity project = projectMapper.selectById(projectId);
        if (project == null) {
            throw new BizException(CoreErrorCode.PROJECT_NOT_FOUND);
        }

        // Verify that target user is a member of the workspace
        WorkspaceMemberEntity workspaceMember = workspaceMemberMapper.selectOne(
                Wrappers.<WorkspaceMemberEntity>lambdaQuery()
                        .eq(WorkspaceMemberEntity::getWorkspaceId, project.getWorkspaceId())
                        .eq(WorkspaceMemberEntity::getUserId, request.userId())
        );
        if (workspaceMember == null) {
            throw new BizException(CoreErrorCode.BAD_REQUEST, "User must be a member of the workspace first");
        }

        ProjectMemberEntity existing = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, request.userId())
        );
        if (existing != null) {
            throw new BizException(CoreErrorCode.MEMBER_ALREADY_EXISTS, "User is already a member of this project");
        }

        ProjectMemberEntity member = new ProjectMemberEntity();
        member.setId(UUID.randomUUID());
        member.setProjectId(projectId);
        member.setUserId(request.userId());
        member.setRole(request.role() != null ? request.role() : ProjectRole.VIEWER);
        projectMemberMapper.insert(member);

        permissionCache.evictProjectRole(projectId, request.userId());

        return getProjectMemberResponse(member.getId());
    }

    /**
     * Reassigns a project member's role, refusing to demote the last
     * {@link ProjectRole#PROJECT_ADMIN}. The affected user's project-role cache entry is
     * evicted.
     *
     * @param projectId project the member belongs to
     * @param memberId  membership row to update
     * @param newRole   role to assign
     * @return the updated member
     * @throws com.litetask.common.core.exception.BizException {@code MEMBER_NOT_FOUND} when the
     *                                                         membership does not exist or does
     *                                                         not belong to {@code projectId},
     *                                                         or {@code BAD_REQUEST} when the
     *                                                         project would be left without a
     *                                                         project admin
     */
    @Transactional
    public ProjectMemberResponse updateProjectMemberRole(UUID projectId, UUID memberId, ProjectRole newRole) {
        ProjectMemberEntity member = projectMemberMapper.selectById(memberId);
        if (member == null || !member.getProjectId().equals(projectId)) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        // Check if leaving project without any PROJECT_ADMIN
        if (member.getRole() == ProjectRole.PROJECT_ADMIN && newRole != ProjectRole.PROJECT_ADMIN) {
            Long adminCount = projectMemberMapper.selectCount(
                    Wrappers.<ProjectMemberEntity>lambdaQuery()
                            .eq(ProjectMemberEntity::getProjectId, projectId)
                            .eq(ProjectMemberEntity::getRole, ProjectRole.PROJECT_ADMIN)
            );
            if (adminCount <= 1) {
                throw new BizException(CoreErrorCode.BAD_REQUEST, "Project must have at least one Project Admin");
            }
        }

        member.setRole(newRole);
        projectMemberMapper.updateById(member);

        permissionCache.evictProjectRole(projectId, member.getUserId());

        return getProjectMemberResponse(memberId);
    }

    /**
     * Removes a member from {@code projectId}, refusing to remove the last
     * {@link ProjectRole#PROJECT_ADMIN}. The removed user's project-role cache entry is
     * evicted.
     *
     * @param projectId project the member belongs to
     * @param memberId  membership row to remove
     * @throws com.litetask.common.core.exception.BizException {@code MEMBER_NOT_FOUND} when the
     *                                                         membership does not exist or does
     *                                                         not belong to {@code projectId},
     *                                                         or {@code BAD_REQUEST} when the
     *                                                         project would be left without a
     *                                                         project admin
     */
    @Transactional
    public void removeProjectMember(UUID projectId, UUID memberId) {
        ProjectMemberEntity member = projectMemberMapper.selectById(memberId);
        if (member == null || !member.getProjectId().equals(projectId)) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        // Check if removing the last PROJECT_ADMIN
        if (member.getRole() == ProjectRole.PROJECT_ADMIN) {
            Long adminCount = projectMemberMapper.selectCount(
                    Wrappers.<ProjectMemberEntity>lambdaQuery()
                            .eq(ProjectMemberEntity::getProjectId, projectId)
                            .eq(ProjectMemberEntity::getRole, ProjectRole.PROJECT_ADMIN)
            );
            if (adminCount <= 1) {
                throw new BizException(CoreErrorCode.BAD_REQUEST, "Project must have at least one Project Admin");
            }
        }

        projectMemberMapper.deleteById(memberId);
        permissionCache.evictProjectRole(projectId, member.getUserId());
    }

    // --- Issue States Listing ---

    /**
     * Lists the issue states of {@code projectId}, ordered by their sort order.
     *
     * @param projectId project whose states to list
     * @return the project's issue states
     */
    public List<IssueStateResponse> listIssueStates(UUID projectId) {
        List<IssueStateEntity> list = issueStateMapper.selectList(
                Wrappers.<IssueStateEntity>lambdaQuery()
                        .eq(IssueStateEntity::getProjectId, projectId)
                        .orderByAsc(IssueStateEntity::getSortOrder)
        );

        return list.stream()
                .map(s -> new IssueStateResponse(
                        s.getId(),
                        s.getProjectId(),
                        s.getName(),
                        s.getCategory(),
                        s.getColor(),
                        s.getSortOrder(),
                        s.getIsDefault()
                ))
                .collect(Collectors.toList());
    }

    // --- retention helpers ---

    private void requireProjectAdmin(UUID projectId, UUID userId) {
        ProjectMemberEntity member = projectMemberMapper.selectOne(
                Wrappers.<ProjectMemberEntity>lambdaQuery()
                        .eq(ProjectMemberEntity::getProjectId, projectId)
                        .eq(ProjectMemberEntity::getUserId, userId)
        );
        if (member == null || member.getRole() != ProjectRole.PROJECT_ADMIN) {
            throw new BizException(CoreErrorCode.FORBIDDEN, "Only a project admin can perform this action");
        }
    }

    private void evictProjectMemberCaches(UUID projectId) {
        List<ProjectMemberEntity> members = projectMemberMapper.selectList(
                Wrappers.<ProjectMemberEntity>lambdaQuery().eq(ProjectMemberEntity::getProjectId, projectId)
        );
        for (ProjectMemberEntity pm : members) {
            permissionCache.evictProjectRole(projectId, pm.getUserId());
        }
    }

    /**
     * Builds the unified lifecycle payload for a project delete/restore. {@code lifecycleVersion} is
     * the post-operation value (the SQL bumps it by 1). {@code parentId} is the parent workspace.
     */
    private ResourceLifecycleEventPayload projectLifecyclePayload(ProjectEntity project, UUID actorId,
                                                                  String operation, Instant deletedAt, Instant purgeAfter) {
        return new ResourceLifecycleEventPayload(
                "Project",
                project.getId(),
                project.getWorkspaceId(),
                project.getId(),
                project.getWorkspaceId(),
                actorId,
                operation,
                project.getLifecycleVersion() + 1,
                deletedAt,
                purgeAfter
        );
    }

    private ProjectMemberResponse getProjectMemberResponse(UUID memberId) {
        ProjectMemberVO vo = projectMapper.selectProjectMemberById(memberId);
        if (vo == null) {
            throw new BizException(CoreErrorCode.MEMBER_NOT_FOUND);
        }

        return new ProjectMemberResponse(
                vo.getId(),
                vo.getProjectId(),
                vo.getUserId(),
                vo.getEmail(),
                vo.getDisplayName(),
                vo.getRole(),
                vo.getJoinedAt()
        );
    }

    private ProjectResponse toResponse(ProjectEntity project, String role, boolean defaultStatesCreated) {
        return new ProjectResponse(
                project.getId(),
                project.getWorkspaceId(),
                project.getName(),
                project.getIdentifier(),
                project.getDescription(),
                project.getStatus(),
                role,
                defaultStatesCreated,
                project.getCreatedAt()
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
