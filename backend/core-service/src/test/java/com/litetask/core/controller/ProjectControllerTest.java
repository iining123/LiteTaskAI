package com.litetask.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.project.ProjectApplicationService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.dto.request.UpdateProjectRequest;
import com.litetask.core.dto.response.ProjectDetailResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.UserCandidateResponse;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ProjectController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
public class ProjectControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ProjectApplicationService projectApplicationService;

    @MockBean
    private PermissionService permissionService;

    @Test
    public void testGetProjectDetail_nonMember_returns403() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Not a project member"))
                .when(permissionService).requireProjectMember(eq(projectId), eq(userId));

        mockMvc.perform(get("/api/v1/projects/" + projectId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "test@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    public void testGetProjectDetail_member_returnsSuccess() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        ProjectDetailResponse detail = new ProjectDetailResponse(
                projectId, UUID.randomUUID(), "Test Project", "TP", "Desc", "ACTIVE", "DEVELOPER", null, 2, 0, LocalDateTime.now(), LocalDateTime.now()
        );

        doNothing().when(permissionService).requireProjectMember(eq(projectId), eq(userId));
        when(projectApplicationService.getProjectDetail(projectId)).thenReturn(detail);

        mockMvc.perform(get("/api/v1/projects/" + projectId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "developer@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("Test Project"))
                .andExpect(jsonPath("$.data.currentUserRole").value("DEVELOPER"));
    }

    @Test
    public void testUpdateProject_viewer_returns403() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UpdateProjectRequest req = new UpdateProjectRequest("New Name", "New Desc", "ACTIVE", null);

        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Permission denied"))
                .when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN));

        mockMvc.perform(patch("/api/v1/projects/" + projectId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "viewer@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    public void testUpdateProject_admin_success() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UpdateProjectRequest req = new UpdateProjectRequest("New Name", "New Desc", "ACTIVE", null);
        ProjectDetailResponse resp = new ProjectDetailResponse(
                projectId, UUID.randomUUID(), "New Name", "TP", "New Desc", "ACTIVE", "PROJECT_ADMIN", null, 2, 0, LocalDateTime.now(), LocalDateTime.now()
        );

        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN));
        when(projectApplicationService.updateProject(eq(projectId), any(UpdateProjectRequest.class))).thenReturn(resp);

        mockMvc.perform(patch("/api/v1/projects/" + projectId)
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("New Name"))
                .andExpect(jsonPath("$.data.description").value("New Desc"));
    }

    @Test
    public void testListProjectMemberCandidates_admin_returnsCandidates() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID candidateUserId = UUID.randomUUID();

        UserCandidateResponse candidate = new UserCandidateResponse(
                candidateUserId, "bob@example.com", "Bob", null, null, "ACTIVE");
        PageResult<UserCandidateResponse> page = PageResult.of(List.of(candidate), 1, 20, 1);

        doNothing().when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN));
        when(projectApplicationService.listProjectMemberCandidates(eq(projectId), eq(1), eq(20), eq("bob"))).thenReturn(page);

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/member-candidates?keyword=bob&page=1&size=20")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].userId").value(candidateUserId.toString()));

        verify(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN));
    }

    @Test
    public void testListProjectMemberCandidates_nonAdmin_returns403() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Project permission denied"))
                .when(permissionService).requireProjectRole(eq(projectId), eq(userId), eq(ProjectRole.PROJECT_ADMIN));

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/member-candidates")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "viewer@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));

        verify(projectApplicationService, never()).listProjectMemberCandidates(any(), anyInt(), anyInt(), any());
    }

    @Test
    public void listProjectTrash_returnsPaginatedTrash() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        TrashItemResponse item = new TrashItemResponse(
                "PROJECT", UUID.randomUUID(), "Trashed Project", workspaceId, UUID.randomUUID(), workspaceId, userId,
                Instant.parse("2026-01-15T10:00:00Z"), Instant.parse("2026-02-14T10:00:00Z"), 1000L, true);
        PageResult<TrashItemResponse> page = PageResult.of(List.of(item), 1, 20, 1);

        // Permission (workspace OWNER/ADMIN or original PROJECT_ADMIN) is enforced in the service;
        // the controller just delegates, so no permissionService stub is needed here.
        when(projectApplicationService.listProjectTrash(eq(workspaceId), eq(1), eq(20))).thenReturn(page);

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId + "/projects/trash?page=1&size=20")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].resourceType").value("PROJECT"))
                .andExpect(jsonPath("$.data.items[0].restorable").value(true))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    public void listProjectTrash_forbiddenByService_returns403() throws Exception {
        UUID workspaceId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // Permission is enforced inside the service (DeletedResourcePermissionService); a forbidden
        // caller surfaces as HTTP 403 through the controller.
        when(projectApplicationService.listProjectTrash(eq(workspaceId), anyInt(), anyInt()))
                .thenThrow(new BizException(CoreErrorCode.FORBIDDEN, "No permission to view project trash"));

        mockMvc.perform(get("/api/v1/workspaces/" + workspaceId + "/projects/trash")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "member@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(CoreErrorCode.FORBIDDEN.getCode()));
    }

    @Test
    public void restoreProject_success_returnsRestoredDetail() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        ProjectDetailResponse detail = new ProjectDetailResponse(
                projectId, UUID.randomUUID(), "Restored Project", "RP", "Desc", "ACTIVE", "PROJECT_ADMIN", null, 2, 0, LocalDateTime.now(), LocalDateTime.now());

        when(projectApplicationService.restoreProject(projectId)).thenReturn(detail);

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/restore")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.name").value("Restored Project"));
    }

    @Test
    public void restoreProject_expired_returnsHttp410AndBusinessCode410001() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // REAL HTTP 410 (HttpStatusAware -> GONE), not the 410xxx prefix.
        when(projectApplicationService.restoreProject(projectId))
                .thenThrow(new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED));

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/restore")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value(410001));
    }

    @Test
    public void restoreProject_parentWorkspaceDeleted_returns409() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(projectApplicationService.restoreProject(projectId))
                .thenThrow(new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED, "Workspace is deleted"));

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/restore")
                .header("X-User-Id", userId.toString())
                .header("X-Username", "admin@example.com"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409001));
    }
}
