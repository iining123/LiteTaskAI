package com.litetask.core.application.permission;

import com.litetask.common.core.exception.BizException;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import com.litetask.core.infrastructure.cache.PermissionCache;
import com.litetask.core.infrastructure.mapper.ProjectMemberMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMemberMapper;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.workspace.WorkspaceEntity;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import com.litetask.core.infrastructure.mapper.WorkspaceMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class PermissionServiceTest {

    private PermissionService permissionService;

    @Mock
    private WorkspaceMemberMapper workspaceMemberMapper;

    @Mock
    private ProjectMemberMapper projectMemberMapper;

    @Mock
    private WorkspaceMapper workspaceMapper;

    @Mock
    private ProjectMapper projectMapper;

    @Mock
    private PermissionCache permissionCache;

    @BeforeEach
    public void setUp() {
        MockitoAnnotations.openMocks(this);
        
        // Mock default active workspace/project
        WorkspaceEntity ws = new WorkspaceEntity();
        ws.setDeleted(false);
        when(workspaceMapper.selectById(any(UUID.class))).thenReturn(ws);

        ProjectEntity proj = new ProjectEntity();
        proj.setDeleted(false);
        when(projectMapper.selectById(any(UUID.class))).thenReturn(proj);

        permissionService = new PermissionServiceImpl(workspaceMemberMapper, projectMemberMapper, workspaceMapper, projectMapper, permissionCache);
    }

    @Test
    public void testRequireWorkspaceMember_cacheHit_success() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(permissionCache.getWorkspaceRole(workspaceId, userId)).thenReturn("MEMBER");

        assertDoesNotThrow(() -> permissionService.requireWorkspaceMember(workspaceId, userId));
        verify(workspaceMemberMapper, never()).selectOne(any());
    }

    @Test
    public void testRequireWorkspaceMember_cacheMissDbHit_success() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(permissionCache.getWorkspaceRole(workspaceId, userId)).thenReturn(null);

        WorkspaceMemberEntity member = new WorkspaceMemberEntity();
        member.setWorkspaceId(workspaceId);
        member.setUserId(userId);
        member.setRole(WorkspaceRole.MEMBER);
        
        when(workspaceMemberMapper.selectOne(any())).thenReturn(member);

        assertDoesNotThrow(() -> permissionService.requireWorkspaceMember(workspaceId, userId));
        verify(permissionCache, times(1)).setWorkspaceRole(workspaceId, userId, "MEMBER");
    }

    @Test
    public void testRequireWorkspaceMember_cacheHitNone_throwsForbidden() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(permissionCache.getWorkspaceRole(workspaceId, userId)).thenReturn("NONE");

        BizException ex = assertThrows(BizException.class, () -> 
                permissionService.requireWorkspaceMember(workspaceId, userId)
        );
        assertEquals(403001, ex.getErrorCode().getCode());
        verify(workspaceMemberMapper, never()).selectOne(any());
    }

    @Test
    public void testRequireWorkspaceRole_roleMismatch_throwsForbidden() {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(permissionCache.getWorkspaceRole(workspaceId, userId)).thenReturn("MEMBER");

        assertThrows(BizException.class, () -> 
                permissionService.requireWorkspaceRole(workspaceId, userId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN)
        );
    }
}
