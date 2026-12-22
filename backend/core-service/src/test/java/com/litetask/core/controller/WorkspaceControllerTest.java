package com.litetask.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.workspace.WorkspaceApplicationService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.dto.request.AddWorkspaceMemberRequest;
import com.litetask.core.dto.response.UserCandidateResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.WorkspaceDetailResponse;
import com.litetask.core.dto.response.WorkspaceMemberResponse;
import com.litetask.core.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = WorkspaceController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
public class WorkspaceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private WorkspaceApplicationService workspaceApplicationService;

    @MockBean
    private PermissionService permissionService;

    @Test
    public void testGetWorkspaceDetail_nonMember_returns403() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Not a workspace member"))
                .when(permissionService).requireWorkspaceMember(eq(workspaceId), eq(userId));

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "test@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    public void testGetWorkspaceDetail_member_returnsSuccess() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        WorkspaceDetailResponse detail = new WorkspaceDetailResponse(
                workspaceId, "Test Workspace", "Desc", userId, "MEMBER", null, 1, 0, LocalDateTime.now(), LocalDateTime.now()
        );

        doNothing().when(permissionService).requireWorkspaceMember(eq(workspaceId), eq(userId));
        when(workspaceApplicationService.getWorkspaceDetail(workspaceId)).thenReturn(detail);

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "test@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("Test Workspace"))
                .andExpect(jsonPath("$.data.currentUserRole").value("MEMBER"));
    }

    @Test
    public void testDeleteWorkspace_owner_deletesSuccessfully() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // Delete delegates to the service (OWNER authorization is enforced inside the service after
        // the idempotency check, so the controller no longer calls permissionService here).
        doNothing().when(workspaceApplicationService).deleteWorkspace(workspaceId);

        mockMvc.perform(delete("/api/v1/workspaces/" + workspaceId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }

    @Test
    public void testDeleteWorkspace_nonOwner_returns403() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // The service's OWNER check throws FORBIDDEN for a non-owner; the handler surfaces it as 403.
        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Only the workspace owner can perform this action"))
                .when(workspaceApplicationService).deleteWorkspace(workspaceId);

        mockMvc.perform(delete("/api/v1/workspaces/" + workspaceId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "member@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    public void listWorkspaceTrash_returnsPaginatedTrash() throws Exception {
        UUID userId = UUID.randomUUID();
        TrashItemResponse item = new TrashItemResponse(
                "WORKSPACE", UUID.randomUUID(), "Trashed WS", UUID.randomUUID(), null, null, userId,
                Instant.parse("2026-01-15T10:00:00Z"), Instant.parse("2026-02-14T10:00:00Z"), 1000L, true);
        PageResult<TrashItemResponse> page = PageResult.of(List.of(item), 1, 20, 1);

        when(workspaceApplicationService.listWorkspaceTrash(eq(1), eq(20))).thenReturn(page);

        mockMvc.perform(get("/api/v1/workspaces/trash?page=1&size=20")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].resourceType").value("WORKSPACE"))
                .andExpect(jsonPath("$.data.items[0].restorable").value(true))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    public void restoreWorkspace_success_returnsRestoredDetail() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        WorkspaceDetailResponse detail = new WorkspaceDetailResponse(
                workspaceId, "Restored WS", "Desc", userId, "OWNER", null, 1, 0, LocalDateTime.now(), LocalDateTime.now());

        when(workspaceApplicationService.restoreWorkspace(workspaceId)).thenReturn(detail);

        mockMvc.perform(post("/api/v1/workspaces/" + workspaceId + "/restore")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("Restored WS"));
    }

    @Test
    public void restoreWorkspace_expired_returnsHttp410AndBusinessCode410001() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // REAL HTTP 410 (HttpStatusAware -> GONE), not the 410xxx prefix (the handler's prefix
        // switch has no 410 branch and would otherwise default to HTTP 200).
        when(workspaceApplicationService.restoreWorkspace(workspaceId))
                .thenThrow(new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED));

        mockMvc.perform(post("/api/v1/workspaces/" + workspaceId + "/restore")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value(410001));
    }

    @Test
    public void testAddWorkspaceMember_owner_success() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID newUserId = UUID.randomUUID();
        
        AddWorkspaceMemberRequest req = new AddWorkspaceMemberRequest(newUserId, null, WorkspaceRole.MEMBER);
        WorkspaceMemberResponse resp = new WorkspaceMemberResponse(UUID.randomUUID(), workspaceId, newUserId, "new@example.com", "New User", null, WorkspaceRole.MEMBER, LocalDateTime.now());

        doNothing().when(permissionService).requireWorkspaceRole(eq(workspaceId), eq(userId), eq(WorkspaceRole.OWNER), eq(WorkspaceRole.ADMIN));
        when(workspaceApplicationService.addWorkspaceMember(eq(workspaceId), any(AddWorkspaceMemberRequest.class))).thenReturn(resp);

        mockMvc.perform(post("/api/v1/workspaces/" + workspaceId + "/members")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.userId").value(newUserId.toString()))
                .andExpect(jsonPath("$.data.role").value("MEMBER"));
    }

    @Test
    public void testListWorkspaceMemberCandidates_admin_returnsCandidates() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID candidateUserId = UUID.randomUUID();

        UserCandidateResponse candidate = new UserCandidateResponse(
                candidateUserId, "alice@example.com", "Alice", null, null, "ACTIVE");
        PageResult<UserCandidateResponse> page = PageResult.of(List.of(candidate), 1, 20, 1);

        doNothing().when(permissionService).requireWorkspaceRole(eq(workspaceId), eq(userId), eq(WorkspaceRole.OWNER), eq(WorkspaceRole.ADMIN));
        when(workspaceApplicationService.listWorkspaceMemberCandidates(eq(workspaceId), eq(1), eq(20), eq("alice"))).thenReturn(page);

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId + "/member-candidates?keyword=alice&page=1&size=20")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "owner@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].email").value("alice@example.com"));

        verify(permissionService).requireWorkspaceRole(eq(workspaceId), eq(userId), eq(WorkspaceRole.OWNER), eq(WorkspaceRole.ADMIN));
    }

    @Test
    public void testListWorkspaceMemberCandidates_nonAdmin_returns403() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Workspace permission denied"))
                .when(permissionService).requireWorkspaceRole(eq(workspaceId), eq(userId), eq(WorkspaceRole.OWNER), eq(WorkspaceRole.ADMIN));

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId + "/member-candidates")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "member@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));

        verify(workspaceApplicationService, never()).listWorkspaceMemberCandidates(any(), anyInt(), anyInt(), any());
    }
}
