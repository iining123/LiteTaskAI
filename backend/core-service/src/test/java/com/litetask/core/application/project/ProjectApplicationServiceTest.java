package com.litetask.core.application.project;

import com.baomidou.mybatisplus.core.metadata.IPage;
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
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddProjectMemberRequest;
import com.litetask.core.dto.request.CreateProjectRequest;
import com.litetask.core.dto.response.ProjectDetailResponse;
import com.litetask.core.dto.response.ProjectMemberResponse;
import com.litetask.core.dto.response.ProjectResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mapper.IssueStateMapper;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserCandidateMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProjectApplicationServiceTest {

    private ProjectMapper projectMapper;
    private ProjectMemberMapper projectMemberMapper;
    private WorkspaceMemberMapper workspaceMemberMapper;
    private UserCandidateMapper userCandidateMapper;
    private IssueMapper issueMapper;
    private IssueStateMapper issueStateMapper;
    private PermissionCache permissionCache;
    private RetentionClock retentionClock;
    private OutboxEventPublisher outboxEventPublisher;
    private DeletedResourcePermissionService deletedResourcePermissionService;
    private ProjectApplicationService service;

    @BeforeEach
    void setUp() {
        projectMapper = mock(ProjectMapper.class);
        projectMemberMapper = mock(ProjectMemberMapper.class);
        workspaceMemberMapper = mock(WorkspaceMemberMapper.class);
        userCandidateMapper = mock(UserCandidateMapper.class);
        issueMapper = mock(IssueMapper.class);
        issueStateMapper = mock(IssueStateMapper.class);
        permissionCache = mock(PermissionCache.class);
        retentionClock = mock(RetentionClock.class);
        outboxEventPublisher = mock(OutboxEventPublisher.class);
        deletedResourcePermissionService = mock(DeletedResourcePermissionService.class);
        service = new ProjectApplicationService(projectMapper, projectMemberMapper, workspaceMemberMapper,
                userCandidateMapper, issueMapper, issueStateMapper, permissionCache, retentionClock,
                outboxEventPublisher, deletedResourcePermissionService);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void createProjectAddsCreatorAsAdminAndInitializesDefaultStates() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));
        when(projectMapper.selectCount(any())).thenReturn(0L);
        when(projectMapper.insert(any(ProjectEntity.class))).thenReturn(1);
        when(projectMemberMapper.insert(any(ProjectMemberEntity.class))).thenReturn(1);
        when(issueStateMapper.insert(any(IssueStateEntity.class))).thenReturn(1);

        ProjectResponse response = service.createProject(workspaceId, new CreateProjectRequest("App", "app", "Desc", null));

        ArgumentCaptor<ProjectEntity> projectCaptor = ArgumentCaptor.forClass(ProjectEntity.class);
        ArgumentCaptor<ProjectMemberEntity> memberCaptor = ArgumentCaptor.forClass(ProjectMemberEntity.class);
        ArgumentCaptor<IssueStateEntity> stateCaptor = ArgumentCaptor.forClass(IssueStateEntity.class);
        verify(projectMapper).insert(projectCaptor.capture());
        verify(projectMemberMapper).insert(memberCaptor.capture());
        verify(issueStateMapper, org.mockito.Mockito.times(4)).insert(stateCaptor.capture());

        ProjectEntity project = projectCaptor.getValue();
        ProjectMemberEntity member = memberCaptor.getValue();
        assertNotNull(project.getId());
        assertEquals(workspaceId, project.getWorkspaceId());
        assertEquals("APP", project.getIdentifier());
        assertEquals(0, project.getIssueNumberCounter());
        assertEquals(Boolean.FALSE, project.getDeleted());
        assertEquals(project.getId(), member.getProjectId());
        assertEquals(userId, member.getUserId());
        assertEquals(ProjectRole.PROJECT_ADMIN, member.getRole());
        assertEquals(ProjectRole.PROJECT_ADMIN.name(), response.currentUserRole());
        assertTrue(response.defaultStatesCreated());

        List<IssueStateEntity> states = stateCaptor.getAllValues();
        assertEquals(List.of("TODO", "IN_PROGRESS", "DONE", "CANCELLED"),
                states.stream().map(IssueStateEntity::getName).toList());
        assertEquals(1, states.stream().filter(IssueStateEntity::getIsDefault).count());
        assertTrue(states.stream().allMatch(state -> project.getId().equals(state.getProjectId())));
        verify(permissionCache).evictProjectRole(project.getId(), userId);
    }

    @Test
    void getProjectDetailUsesActualOpenIssueCount() {
        UUID userId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setName("App");
        project.setIdentifier("APP");
        project.setStatus("ACTIVE");
        project.setDeleted(false);
        when(projectMapper.selectById(projectId)).thenReturn(project);

        ProjectMemberEntity member = new ProjectMemberEntity();
        member.setProjectId(projectId);
        member.setUserId(userId);
        member.setRole(ProjectRole.PROJECT_ADMIN);
        when(projectMemberMapper.selectOne(any())).thenReturn(member);
        when(projectMemberMapper.selectCount(any())).thenReturn(2L);
        when(issueMapper.selectCount(any())).thenReturn(7L);

        ProjectDetailResponse response = service.getProjectDetail(projectId);

        assertEquals(7, response.issueCount());
        verify(issueMapper).selectCount(any());
    }

    @Test
    void listProjectMemberCandidates_projectNotFound_throws() {
        UUID projectId = UUID.randomUUID();
        when(projectMapper.selectById(projectId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> service.listProjectMemberCandidates(projectId, 1, 20, null));
        assertEquals(CoreErrorCode.PROJECT_NOT_FOUND, ex.getErrorCode());
        verifyNoInteractions(userCandidateMapper);
    }

    @Test
    void addProjectMember_notWorkspaceMember_throws400() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        AddProjectMemberRequest request = new AddProjectMemberRequest(userId, ProjectRole.VIEWER);

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(UUID.randomUUID());
        when(projectMapper.selectById(projectId)).thenReturn(project);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.addProjectMember(projectId, request));
        assertEquals(CoreErrorCode.BAD_REQUEST, ex.getErrorCode());
        assertTrue(ex.getMessage().contains("workspace"));
        verify(projectMemberMapper, never()).insert(any(ProjectMemberEntity.class));
    }

    @Test
    void addProjectMember_alreadyMember_throws409() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        AddProjectMemberRequest request = new AddProjectMemberRequest(userId, ProjectRole.VIEWER);

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(UUID.randomUUID());
        when(projectMapper.selectById(projectId)).thenReturn(project);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(new WorkspaceMemberEntity());
        when(projectMemberMapper.selectOne(any())).thenReturn(new ProjectMemberEntity());

        BizException ex = assertThrows(BizException.class, () -> service.addProjectMember(projectId, request));
        assertEquals(CoreErrorCode.MEMBER_ALREADY_EXISTS, ex.getErrorCode());
        verify(projectMemberMapper, never()).insert(any(ProjectMemberEntity.class));
    }

    @Test
    void addProjectMember_success_responseComplete_roleDefaultsViewer() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        AddProjectMemberRequest request = new AddProjectMemberRequest(userId, null);

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        when(projectMapper.selectById(projectId)).thenReturn(project);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(new WorkspaceMemberEntity());
        when(projectMemberMapper.selectOne(any())).thenReturn(null);

        ProjectMemberVO vo = new ProjectMemberVO();
        vo.setProjectId(projectId);
        vo.setUserId(userId);
        vo.setEmail("dev@example.com");
        vo.setDisplayName("Dev User");
        vo.setRole(ProjectRole.VIEWER);
        vo.setJoinedAt(LocalDateTime.now());
        when(projectMapper.selectProjectMemberById(any())).thenReturn(vo);

        ProjectMemberResponse response = service.addProjectMember(projectId, request);

        assertEquals("dev@example.com", response.email());
        assertEquals("Dev User", response.displayName());
        assertEquals(ProjectRole.VIEWER, response.role());

        ArgumentCaptor<ProjectMemberEntity> captor = ArgumentCaptor.forClass(ProjectMemberEntity.class);
        verify(projectMemberMapper).insert(captor.capture());
        assertEquals(ProjectRole.VIEWER, captor.getValue().getRole());
        verify(permissionCache).evictProjectRole(projectId, userId);
    }

    // --- recoverable delete / restore / trash (mirror IssueApplicationServiceTest) ---

    @Test
    void deleteProject_writesLifecycleFieldsAndPublishesEvents() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setLifecycleVersion(0L);
        when(projectMapper.selectActiveByIdForUpdate(projectId)).thenReturn(project);

        ProjectMemberEntity admin = new ProjectMemberEntity();
        admin.setRole(ProjectRole.PROJECT_ADMIN);
        admin.setUserId(userId);
        when(projectMemberMapper.selectOne(any())).thenReturn(admin);

        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-15T10:00:00");
        when(retentionClock.now()).thenReturn(deletedAt);
        when(retentionClock.purgeAfter(deletedAt)).thenReturn(purgeAfter);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(projectMapper.softDeleteById(eq(projectId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt))).thenReturn(1);

        when(projectMemberMapper.selectList(any())).thenReturn(List.of(admin));

        service.deleteProject(projectId);

        verify(projectMapper).softDeleteById(eq(projectId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt));
        verify(permissionCache).evictProjectRole(projectId, userId);
        verify(outboxEventPublisher).publishEvent(eq("project.deleted"), any(ResourceLifecycleEventPayload.class));
        verify(outboxEventPublisher).publishEvent(eq("rag.project.delete_scope"), any(ResourceLifecycleEventPayload.class));

        ArgumentCaptor<ResourceLifecycleEventPayload> captor = ArgumentCaptor.forClass(ResourceLifecycleEventPayload.class);
        verify(outboxEventPublisher).publishEvent(eq("project.deleted"), captor.capture());
        ResourceLifecycleEventPayload payload = captor.getValue();
        assertEquals("Project", payload.resourceType());
        assertEquals(projectId, payload.resourceId());
        assertEquals(workspaceId, payload.workspaceId());
        assertEquals(projectId, payload.projectId());
        assertEquals(workspaceId, payload.parentId());
        assertEquals(userId, payload.actorId());
        assertEquals("DELETED", payload.operation());
        assertEquals(1L, payload.lifecycleVersion());
        assertEquals(deletedAt, payload.deletedAt());
        assertEquals(purgeAfter, payload.purgeAfter());
    }

    @Test
    void deleteProject_alreadyDeleted_isIdempotentNoEventNoExtension() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));
        when(projectMapper.selectActiveByIdForUpdate(projectId)).thenReturn(null);

        service.deleteProject(projectId);

        verify(projectMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
        verify(permissionCache, never()).evictProjectRole(any(), any());
    }

    @Test
    void deleteProject_nonAdmin_throwsForbidden() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "viewer@example.com", "Viewer"));

        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        when(projectMapper.selectActiveByIdForUpdate(projectId)).thenReturn(project);

        ProjectMemberEntity viewer = new ProjectMemberEntity();
        viewer.setRole(ProjectRole.VIEWER);
        when(projectMemberMapper.selectOne(any())).thenReturn(viewer);

        BizException ex = assertThrows(BizException.class, () -> service.deleteProject(projectId));
        assertEquals(CoreErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(projectMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreProject_success_clearsLifecyclePublishesEventsAndReturnsDetail() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setLifecycleVersion(1L);
        project.setPurgeAfter(purgeAfter);
        when(projectMapper.selectDeletedByIdForUpdate(projectId)).thenReturn(project);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-20T10:00:00");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(projectMapper.restoreById(eq(projectId), eq(now), eq(updatedAt))).thenReturn(1);

        when(projectMemberMapper.selectList(any())).thenReturn(List.of());
        // getProjectDetail dependencies
        when(projectMapper.selectById(projectId)).thenReturn(project);
        when(projectMemberMapper.selectOne(any())).thenReturn(null);
        when(projectMemberMapper.selectCount(any())).thenReturn(1L);
        when(issueMapper.selectCount(any())).thenReturn(0L);

        ProjectDetailResponse response = service.restoreProject(projectId);

        assertNotNull(response);
        verify(projectMapper).restoreById(eq(projectId), eq(now), eq(updatedAt));
        verify(deletedResourcePermissionService).requireProjectRestorer(projectId, workspaceId, userId);
        verify(outboxEventPublisher).publishEvent(eq("project.restored"), any(ResourceLifecycleEventPayload.class));
        verify(outboxEventPublisher).publishEvent(eq("rag.project.reindex_scope"), any(ResourceLifecycleEventPayload.class));
    }

    @Test
    void restoreProject_notDeleted_throwsNotFound() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));
        when(projectMapper.selectDeletedByIdForUpdate(projectId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.restoreProject(projectId));
        assertEquals(CoreErrorCode.PROJECT_NOT_FOUND, ex.getErrorCode());
        verify(projectMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreProject_expired_throwsRestoreExpired() {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        Instant purgeAfter = Instant.parse("2026-01-10T10:00:00Z"); // in the past
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setPurgeAfter(purgeAfter);
        when(projectMapper.selectDeletedByIdForUpdate(projectId)).thenReturn(project);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> service.restoreProject(projectId));
        assertEquals(CoreErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
        verify(projectMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreProject_parentWorkspaceDeleted_throwsParentDeleted() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setPurgeAfter(purgeAfter);
        when(projectMapper.selectDeletedByIdForUpdate(projectId)).thenReturn(project);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        doThrow(new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED))
                .when(deletedResourcePermissionService).requireProjectRestorer(projectId, workspaceId, userId);

        BizException ex = assertThrows(BizException.class, () -> service.restoreProject(projectId));
        assertEquals(CoreErrorCode.PARENT_RESOURCE_DELETED, ex.getErrorCode());
        verify(projectMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void listProjectTrash_returnsPaginatedTrash() {
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));
        UUID workspaceId = UUID.randomUUID();

        UUID projectId = UUID.randomUUID();
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setWorkspaceId(workspaceId);
        project.setName("Trashed Project");
        project.setDeletedAt(deletedAt);
        project.setPurgeAfter(purgeAfter);

        @SuppressWarnings("unchecked")
        IPage<ProjectEntity> trashPage = mock(IPage.class);
        when(trashPage.getRecords()).thenReturn(List.of(project));
        when(trashPage.getTotal()).thenReturn(1L);
        // Workspace OWNER/ADMIN sees every deleted project in the workspace (unfiltered query).
        when(deletedResourcePermissionService.isWorkspaceAdminOrOwner(workspaceId, userId)).thenReturn(true);
        when(projectMapper.selectTrashPage(any(Page.class), eq(workspaceId))).thenReturn(trashPage);

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);

        PageResult<TrashItemResponse> result = service.listProjectTrash(workspaceId, 1, 20);

        assertEquals(1L, result.getTotal());
        TrashItemResponse item = result.getItems().get(0);
        assertEquals("PROJECT", item.resourceType());
        assertEquals(projectId, item.resourceId());
        assertEquals("Trashed Project", item.displayName());
        assertEquals(workspaceId, item.workspaceId());
        assertEquals(projectId, item.projectId());
        assertEquals(workspaceId, item.parentId());
        assertTrue(item.restorable());
    }

    @Test
    void listProjectTrash_projectAdminSeesOnlyOwnProjects_noCrossProjectLeak() {
        // Blocking review issue #2: a PROJECT_ADMIN (who is NOT a workspace OWNER/ADMIN) must see
        // only the deleted projects they administer, via the filtered query - never the workspace's
        // other deleted projects.
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "padmin@example.com", "PA"));
        UUID workspaceId = UUID.randomUUID();

        UUID ownProjectId = UUID.randomUUID();
        ProjectEntity ownProject = new ProjectEntity();
        ownProject.setId(ownProjectId);
        ownProject.setWorkspaceId(workspaceId);
        ownProject.setName("Own Trashed Project");
        ownProject.setDeletedAt(Instant.parse("2026-01-15T10:00:00Z"));
        ownProject.setPurgeAfter(Instant.parse("2026-02-14T10:00:00Z"));

        @SuppressWarnings("unchecked")
        IPage<ProjectEntity> trashPage = mock(IPage.class);
        when(trashPage.getRecords()).thenReturn(List.of(ownProject));
        when(trashPage.getTotal()).thenReturn(1L);
        // Not a workspace OWNER/ADMIN -> the filtered query is used.
        when(deletedResourcePermissionService.isWorkspaceAdminOrOwner(workspaceId, userId)).thenReturn(false);
        when(projectMapper.selectTrashPageForProjectAdmin(any(Page.class), eq(workspaceId), eq(userId)))
                .thenReturn(trashPage);

        when(retentionClock.now()).thenReturn(Instant.parse("2026-01-20T10:00:00Z"));
        when(retentionClock.isRestorable(any())).thenReturn(true);

        PageResult<TrashItemResponse> result = service.listProjectTrash(workspaceId, 1, 20);

        assertEquals(1L, result.getTotal());
        assertEquals(ownProjectId, result.getItems().get(0).resourceId());
        // The unfiltered (see-all) query must NOT be called for a non-workspace-admin.
        verify(projectMapper, never()).selectTrashPage(any(Page.class), eq(workspaceId));
        verify(projectMapper).selectTrashPageForProjectAdmin(any(Page.class), eq(workspaceId), eq(userId));
    }
}
