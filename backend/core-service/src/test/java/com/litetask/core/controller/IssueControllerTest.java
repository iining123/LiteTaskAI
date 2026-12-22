package com.litetask.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.application.issue.IssueQueryService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.dto.request.CreateIssueRequest;
import com.litetask.core.dto.request.UpdateIssueRequest;
import com.litetask.core.dto.request.UpdateIssueStateIdRequest;
import com.litetask.core.dto.response.IssueDetailResponse;
import com.litetask.core.dto.response.IssueStateResponse;
import com.litetask.core.dto.response.TrashItemResponse;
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
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = IssueController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
public class IssueControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private IssueApplicationService issueApplicationService;

    @MockBean
    private IssueQueryService issueQueryService;

    @Test
    public void testGetIssueDetail_success() throws Exception {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        IssueDetailResponse detail = new IssueDetailResponse(
                issueId, workspaceId, projectId, 1, "PROJ-1", "Test Issue", "Desc",
                new IssueStateResponse(UUID.randomUUID(), projectId, "TODO", "BACKLOG", "#FFF", 1000, true),
                "HIGH", new IssueDetailResponse.CreatedByVO(UUID.randomUUID(), "Creator"),
                Collections.emptyList(), Collections.emptyList(), null, null, 0, 0, false,
                Collections.emptyList(), LocalDateTime.now(), LocalDateTime.now()
        );

        when(issueApplicationService.getIssueDetail(eq(issueId))).thenReturn(detail);

        mockMvc.perform(get("/api/v1/issues/" + issueId)
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.title").value("Test Issue"))
                .andExpect(jsonPath("$.data.issueKey").value("PROJ-1"));
    }

    @Test
    public void testCreateIssue_success() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();

        CreateIssueRequest req = new CreateIssueRequest(
                "New Issue", "Desc", null, "HIGH",
                Collections.emptyList(), Collections.emptyList(), null, null
        );

        IssueDetailResponse detail = new IssueDetailResponse(
                issueId, workspaceId, projectId, 2, "PROJ-2", "New Issue", "Desc",
                null, "HIGH", new IssueDetailResponse.CreatedByVO(UUID.randomUUID(), "Creator"),
                Collections.emptyList(), Collections.emptyList(), null, null, 0, 0, false,
                Collections.emptyList(), LocalDateTime.now(), LocalDateTime.now()
        );

        when(issueApplicationService.createIssue(eq(projectId), any(CreateIssueRequest.class))).thenReturn(detail);

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/issues")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.title").value("New Issue"))
                .andExpect(jsonPath("$.data.issueKey").value("PROJ-2"));
    }

    @Test
    public void testCreateIssue_blankTitle_returns400() throws Exception {
        UUID projectId = UUID.randomUUID();

        // Blank title must be rejected by @Valid before reaching the service
        CreateIssueRequest req = new CreateIssueRequest(
                "   ", "Desc", null, "HIGH",
                Collections.emptyList(), Collections.emptyList(), null, null
        );

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/issues")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Title")));

        verifyNoInteractions(issueApplicationService);
    }

    @Test
    public void testUpdateIssue_blankTitle_returns400() throws Exception {
        UUID issueId = UUID.randomUUID();
        UpdateIssueRequest req = new UpdateIssueRequest("   ", null, null, null, null);

        mockMvc.perform(patch("/api/v1/issues/" + issueId)
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Title")));

        verifyNoInteractions(issueApplicationService);
    }

    @Test
    public void testUpdateIssueState_missingStateId_returns400() throws Exception {
        UUID issueId = UUID.randomUUID();
        UpdateIssueStateIdRequest req = new UpdateIssueStateIdRequest(null);

        mockMvc.perform(patch("/api/v1/issues/" + issueId + "/state")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("State ID")));

        verifyNoInteractions(issueApplicationService);
    }

    @Test
    public void restoreIssue_success_returnsRestoredDetail() throws Exception {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();

        IssueDetailResponse detail = new IssueDetailResponse(
                issueId, workspaceId, projectId, 1, "PROJ-1", "Restored", "Desc",
                null, "HIGH", new IssueDetailResponse.CreatedByVO(UUID.randomUUID(), "Creator"),
                Collections.emptyList(), Collections.emptyList(), null, null, 0, 0, false,
                Collections.emptyList(), LocalDateTime.now(), LocalDateTime.now()
        );
        when(issueApplicationService.restoreIssue(eq(issueId))).thenReturn(detail);

        mockMvc.perform(post("/api/v1/issues/" + issueId + "/restore")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.title").value("Restored"));
    }

    @Test
    public void restoreIssue_expired_returnsHttp410AndBusinessCode410001() throws Exception {
        UUID issueId = UUID.randomUUID();
        // The service surfaces RESOURCE_RESTORE_EXPIRED; GlobalExceptionHandler must resolve it to a
        // REAL HTTP 410 (HttpStatusAware -> GONE). The GlobalExceptionHandler prefix switch has no
        // 410 branch and would otherwise default to HTTP 200, so this asserts the status comes from
        // HttpStatusAware and NOT from the 410xxx prefix.
        when(issueApplicationService.restoreIssue(eq(issueId)))
                .thenThrow(new BizException(CoreErrorCode.RESOURCE_RESTORE_EXPIRED));

        mockMvc.perform(post("/api/v1/issues/" + issueId + "/restore")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value(410001));
    }

    @Test
    public void restoreIssue_parentDeleted_returns409() throws Exception {
        UUID issueId = UUID.randomUUID();
        when(issueApplicationService.restoreIssue(eq(issueId)))
                .thenThrow(new BizException(CoreErrorCode.PARENT_RESOURCE_DELETED));

        mockMvc.perform(post("/api/v1/issues/" + issueId + "/restore")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409001));
    }

    @Test
    public void listIssueTrash_returnsPaginatedTrash() throws Exception {
        UUID projectId = UUID.randomUUID();
        TrashItemResponse item = new TrashItemResponse(
                "ISSUE", UUID.randomUUID(), "Deleted", UUID.randomUUID(), projectId, projectId,
                UUID.randomUUID(), Instant.parse("2026-01-15T10:00:00Z"),
                Instant.parse("2026-02-14T10:00:00Z"), 2592000L, true
        );
        PageResult<TrashItemResponse> page = PageResult.of(List.of(item), 1, 20, 1);
        when(issueQueryService.getIssueTrashPage(eq(projectId), eq(1), eq(20))).thenReturn(page);

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/issues/trash")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].resourceType").value("ISSUE"))
                .andExpect(jsonPath("$.data.items[0].restorable").value(true))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    public void listIssueTrash_nonAdmin_returns403() throws Exception {
        UUID projectId = UUID.randomUUID();
        when(issueQueryService.getIssueTrashPage(eq(projectId), anyInt(), anyInt()))
                .thenThrow(new BizException(CoreErrorCode.FORBIDDEN));

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/issues/trash")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403001));
    }
}
