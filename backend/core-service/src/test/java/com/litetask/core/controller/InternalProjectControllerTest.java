package com.litetask.core.controller;

import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.core.infrastructure.filter.UserContextFilter;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link InternalProjectController} - the project -> workspace-id lookup infra-service uses to
 * verify a client-supplied {@code (projectId, workspaceId)} pair (cross-workspace trash auth fix).
 */
@WebMvcTest(controllers = InternalProjectController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class InternalProjectControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ProjectMapper projectMapper;

    @Test
    void getWorkspaceId_returnsWorkspaceId() throws Exception {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        when(projectMapper.selectWorkspaceIdById(projectId)).thenReturn(workspaceId);

        mockMvc.perform(get("/internal/api/v1/projects/{projectId}/workspace-id", projectId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workspaceId").value(workspaceId.toString()));
    }

    @Test
    void getWorkspaceId_returns404WhenProjectNotFound() throws Exception {
        UUID projectId = UUID.randomUUID();
        when(projectMapper.selectWorkspaceIdById(projectId)).thenReturn(null);

        mockMvc.perform(get("/internal/api/v1/projects/{projectId}/workspace-id", projectId))
                .andExpect(status().isNotFound());
    }
}
