package com.litetask.core.application.workspace;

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
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.project.ProjectMemberEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.domain.workspace.WorkspaceMemberVO;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.dto.request.AddWorkspaceMemberRequest;
import com.litetask.core.dto.request.CreateWorkspaceRequest;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.WorkspaceDetailResponse;
import com.litetask.core.dto.response.WorkspaceMemberResponse;
import com.litetask.core.dto.response.WorkspaceResponse;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.UserCandidateMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorkspaceApplicationServiceTest {

    private WorkspaceMapper workspaceMapper;
    private WorkspaceMemberMapper workspaceMemberMapper;
    private ProjectMapper projectMapper;
    private ProjectMemberMapper projectMemberMapper;
    private UserCandidateMapper userCandidateMapper;
    private PermissionCache permissionCache;
    private RetentionClock retentionClock;
    private OutboxEventPublisher outboxEventPublisher;
    private DeletedResourcePermissionService deletedResourcePermissionService;
    private WorkspaceApplicationService service;

    @BeforeEach
    void setUp() {
        workspaceMapper = mock(WorkspaceMapper.class);
        workspaceMemberMapper = mock(WorkspaceMemberMapper.class);
        projectMapper = mock(ProjectMapper.class);
        projectMemberMapper = mock(ProjectMemberMapper.class);
        userCandidateMapper = mock(UserCandidateMapper.class);
        permissionCache = mock(PermissionCache.class);
        retentionClock = mock(RetentionClock.class);
        outboxEventPublisher = mock(OutboxEventPublisher.class);
        deletedResourcePermissionService = mock(DeletedResourcePermissionService.class);
        service = new WorkspaceApplicationService(workspaceMapper, workspaceMemberMapper, projectMapper,
                projectMemberMapper, userCandidateMapper, permissionCache, retentionClock,
                outboxEventPublisher, deletedResourcePermissionService);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void createWorkspaceAddsCreatorAsOwnerAndEvictsPermissionCache() {
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));
        when(workspaceMapper.insert(any(WorkspaceEntity.class))).thenReturn(1);
        when(workspaceMemberMapper.insert(any(WorkspaceMemberEntity.class))).thenReturn(1);

        WorkspaceResponse response = service.createWorkspace(new CreateWorkspaceRequest("Team", "Desc", null));

        ArgumentCaptor<WorkspaceEntity> workspaceCaptor = ArgumentCaptor.forClass(WorkspaceEntity.class);
        ArgumentCaptor<WorkspaceMemberEntity> memberCaptor = ArgumentCaptor.forClass(WorkspaceMemberEntity.class);
        verify(workspaceMapper).insert(workspaceCaptor.capture());
        verify(workspaceMemberMapper).insert(memberCaptor.capture());

        WorkspaceEntity workspace = workspaceCaptor.getValue();
        WorkspaceMemberEntity member = memberCaptor.getValue();
        assertNotNull(workspace.getId());
        assertEquals("Team", workspace.getName());
        assertEquals(userId, workspace.getOwnerId());
        assertEquals(Boolean.FALSE, workspace.getDeleted());
        assertEquals(workspace.getId(), member.getWorkspaceId());
        assertEquals(userId, member.getUserId());
        assertEquals(WorkspaceRole.OWNER, member.getRole());
        assertEquals(WorkspaceRole.OWNER.name(), response.currentUserRole());
        verify(permissionCache).evictWorkspaceRole(workspace.getId(), userId);
    }

    @Test
    void listWorkspaceMemberCandidates_workspaceNotFound_throws() {
        UUID workspaceId = UUID.randomUUID();
        when(workspaceMapper.selectById(workspaceId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> service.listWorkspaceMemberCandidates(workspaceId, 1, 20, null));
        assertEquals(CoreErrorCode.WORKSPACE_NOT_FOUND, ex.getErrorCode());
        verifyNoInteractions(userCandidateMapper);
    }

    @Test
    void addWorkspaceMember_byEmail_success_returnsCompleteResponse() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID targetUserId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        AddWorkspaceMemberRequest request = new AddWorkspaceMemberRequest(null, "new@example.com", WorkspaceRole.MEMBER);

        // First selectOne = current user (ADMIN), second selectOne = existing-member check (none)
        WorkspaceMemberEntity currentMember = new WorkspaceMemberEntity();
        currentMember.setRole(WorkspaceRole.ADMIN);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(currentMember, null);
        when(workspaceMemberMapper.findUserIdByEmail("new@example.com")).thenReturn(targetUserId);

        WorkspaceMemberVO vo = new WorkspaceMemberVO();
        vo.setWorkspaceId(workspaceId);
        vo.setUserId(targetUserId);
        vo.setEmail("new@example.com");
        vo.setDisplayName("New User");
        vo.setRole(WorkspaceRole.MEMBER);
        vo.setJoinedAt(LocalDateTime.now());
        when(workspaceMapper.selectWorkspaceMemberById(any())).thenReturn(vo);

        WorkspaceMemberResponse response = service.addWorkspaceMember(workspaceId, request);

        assertEquals("new@example.com", response.email());
        assertEquals("New User", response.displayName());

        ArgumentCaptor<WorkspaceMemberEntity> captor = ArgumentCaptor.forClass(WorkspaceMemberEntity.class);
        verify(workspaceMemberMapper).insert(captor.capture());
        assertEquals(targetUserId, captor.getValue().getUserId());
        assertEquals(WorkspaceRole.MEMBER, captor.getValue().getRole());
        verify(permissionCache).evictWorkspaceRole(workspaceId, targetUserId);
    }

    @Test
    void addWorkspaceMember_alreadyMember_throws409() {
        UUID userId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID targetUserId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "admin@example.com", "Admin"));

        AddWorkspaceMemberRequest request = new AddWorkspaceMemberRequest(targetUserId, null, WorkspaceRole.MEMBER);

        WorkspaceMemberEntity currentMember = new WorkspaceMemberEntity();
        currentMember.setRole(WorkspaceRole.ADMIN);
        WorkspaceMemberEntity existing = new WorkspaceMemberEntity();
        when(workspaceMemberMapper.selectOne(any())).thenReturn(currentMember, existing);

        BizException ex = assertThrows(BizException.class,
                () -> service.addWorkspaceMember(workspaceId, request));
        assertEquals(CoreErrorCode.MEMBER_ALREADY_EXISTS, ex.getErrorCode());
        verify(workspaceMemberMapper, never()).insert(any(WorkspaceMemberEntity.class));
        verify(permissionCache, never()).evictWorkspaceRole(any(), any());
    }

    // --- recoverable delete / restore / trash (mirror IssueApplicationServiceTest) ---

    @Test
    void deleteWorkspace_writesLifecycleFieldsAndPublishesEvents() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));

        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setOwnerId(userId);
        ws.setLifecycleVersion(0L);
        when(workspaceMapper.selectActiveByIdForUpdate(workspaceId)).thenReturn(ws);

        WorkspaceMemberEntity owner = new WorkspaceMemberEntity();
        owner.setRole(WorkspaceRole.OWNER);
        owner.setUserId(userId);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(owner);

        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-15T10:00:00");
        when(retentionClock.now()).thenReturn(deletedAt);
        when(retentionClock.purgeAfter(deletedAt)).thenReturn(purgeAfter);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(workspaceMapper.softDeleteById(eq(workspaceId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt))).thenReturn(1);

        // cache eviction: workspace members (1) + no projects under the workspace
        when(workspaceMemberMapper.selectList(any())).thenReturn(List.of(owner));
        when(projectMapper.selectList(any())).thenReturn(List.of());

        service.deleteWorkspace(workspaceId);

        verify(workspaceMapper).softDeleteById(eq(workspaceId), eq(userId), eq(deletedAt), eq(purgeAfter), eq(updatedAt));
        verify(permissionCache).evictWorkspaceRole(workspaceId, userId);
        verify(outboxEventPublisher).publishEvent(eq("workspace.deleted"), any(ResourceLifecycleEventPayload.class));
        verify(outboxEventPublisher).publishEvent(eq("rag.workspace.delete_scope"), any(ResourceLifecycleEventPayload.class));

        ArgumentCaptor<ResourceLifecycleEventPayload> captor = ArgumentCaptor.forClass(ResourceLifecycleEventPayload.class);
        verify(outboxEventPublisher).publishEvent(eq("workspace.deleted"), captor.capture());
        ResourceLifecycleEventPayload payload = captor.getValue();
        assertEquals("Workspace", payload.resourceType());
        assertEquals(workspaceId, payload.resourceId());
        assertEquals(workspaceId, payload.workspaceId());
        assertEquals(userId, payload.actorId());
        assertEquals("DELETED", payload.operation());
        assertEquals(1L, payload.lifecycleVersion());
        assertEquals(deletedAt, payload.deletedAt());
        assertEquals(purgeAfter, payload.purgeAfter());
    }

    @Test
    void deleteWorkspace_alreadyDeleted_isIdempotentNoEventNoExtension() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));
        when(workspaceMapper.selectActiveByIdForUpdate(workspaceId)).thenReturn(null);

        service.deleteWorkspace(workspaceId);

        verify(workspaceMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
        verify(permissionCache, never()).evictWorkspaceRole(any(), any());
    }

    @Test
    void deleteWorkspace_nonOwner_throwsForbidden() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "member@example.com", "Member"));

        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        when(workspaceMapper.selectActiveByIdForUpdate(workspaceId)).thenReturn(ws);

        WorkspaceMemberEntity member = new WorkspaceMemberEntity();
        member.setRole(WorkspaceRole.MEMBER);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(member);

        BizException ex = assertThrows(BizException.class, () -> service.deleteWorkspace(workspaceId));
        assertEquals(CoreErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(workspaceMapper, never()).softDeleteById(any(), any(), any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreWorkspace_success_clearsLifecyclePublishesEventsAndReturnsDetail() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setOwnerId(userId);
        ws.setLifecycleVersion(1L);
        ws.setPurgeAfter(purgeAfter);
        when(workspaceMapper.selectDeletedByIdForUpdate(workspaceId)).thenReturn(ws);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        LocalDateTime updatedAt = LocalDateTime.parse("2026-01-20T10:00:00");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.nowLocal()).thenReturn(updatedAt);
        when(workspaceMapper.restoreById(eq(workspaceId), eq(now), eq(updatedAt))).thenReturn(1);

        // cache eviction
        when(workspaceMemberMapper.selectList(any())).thenReturn(List.of());
        when(projectMapper.selectList(any())).thenReturn(List.of());
        // getWorkspaceDetail dependencies
        when(workspaceMapper.selectById(workspaceId)).thenReturn(ws);
        when(workspaceMemberMapper.selectOne(any())).thenReturn(null);
        when(workspaceMemberMapper.selectCount(any())).thenReturn(1L);
        when(projectMapper.selectCount(any())).thenReturn(0L);

        WorkspaceDetailResponse response = service.restoreWorkspace(workspaceId);

        assertNotNull(response);
        verify(workspaceMapper).restoreById(eq(workspaceId), eq(now), eq(updatedAt));
        verify(deletedResourcePermissionService).requireWorkspaceOwnerRestorer(workspaceId, userId);
        verify(outboxEventPublisher).publishEvent(eq("workspace.restored"), any(ResourceLifecycleEventPayload.class));
        verify(outboxEventPublisher).publishEvent(eq("rag.workspace.reindex_scope"), any(ResourceLifecycleEventPayload.class));
    }

    @Test
    void restoreWorkspace_notDeleted_throwsNotFound() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));
        when(workspaceMapper.selectDeletedByIdForUpdate(workspaceId)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.restoreWorkspace(workspaceId));
        assertEquals(CoreErrorCode.WORKSPACE_NOT_FOUND, ex.getErrorCode());
        verify(workspaceMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreWorkspace_expired_throwsRestoreExpired() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));

        Instant purgeAfter = Instant.parse("2026-01-10T10:00:00Z"); // in the past
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setPurgeAfter(purgeAfter);
        when(workspaceMapper.selectDeletedByIdForUpdate(workspaceId)).thenReturn(ws);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(false);

        BizException ex = assertThrows(BizException.class, () -> service.restoreWorkspace(workspaceId));
        assertEquals(CoreErrorCode.RESOURCE_RESTORE_EXPIRED, ex.getErrorCode());
        verify(workspaceMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void restoreWorkspace_nonOwner_throwsForbidden() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "member@example.com", "Member"));

        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setPurgeAfter(purgeAfter);
        when(workspaceMapper.selectDeletedByIdForUpdate(workspaceId)).thenReturn(ws);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);
        doThrow(new BizException(CoreErrorCode.FORBIDDEN))
                .when(deletedResourcePermissionService).requireWorkspaceOwnerRestorer(workspaceId, userId);

        BizException ex = assertThrows(BizException.class, () -> service.restoreWorkspace(workspaceId));
        assertEquals(CoreErrorCode.FORBIDDEN, ex.getErrorCode());
        verify(workspaceMapper, never()).restoreById(any(), any(), any());
        verifyNoInteractions(outboxEventPublisher);
    }

    @Test
    void listWorkspaceTrash_returnsPaginatedTrashScopedToOwner() {
        UUID userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "owner@example.com", "Owner"));

        UUID workspaceId = UUID.randomUUID();
        Instant deletedAt = Instant.parse("2026-01-15T10:00:00Z");
        Instant purgeAfter = Instant.parse("2026-02-14T10:00:00Z");
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setId(workspaceId);
        ws.setName("Trashed WS");
        ws.setDeletedBy(userId);
        ws.setDeletedAt(deletedAt);
        ws.setPurgeAfter(purgeAfter);

        @SuppressWarnings("unchecked")
        IPage<WorkspaceEntity> trashPage = mock(IPage.class);
        when(trashPage.getRecords()).thenReturn(List.of(ws));
        when(trashPage.getTotal()).thenReturn(1L);
        when(workspaceMapper.selectTrashPageForOwner(any(Page.class), eq(userId))).thenReturn(trashPage);

        Instant now = Instant.parse("2026-01-20T10:00:00Z");
        when(retentionClock.now()).thenReturn(now);
        when(retentionClock.isRestorable(purgeAfter)).thenReturn(true);

        PageResult<TrashItemResponse> result = service.listWorkspaceTrash(1, 20);

        assertEquals(1L, result.getTotal());
        TrashItemResponse item = result.getItems().get(0);
        assertEquals("WORKSPACE", item.resourceType());
        assertEquals(workspaceId, item.resourceId());
        assertEquals("Trashed WS", item.displayName());
        assertEquals(workspaceId, item.workspaceId());
        assertTrue(item.restorable());
        assertEquals(Duration.between(now, purgeAfter).toSeconds(), item.remainingSeconds());
    }
}
