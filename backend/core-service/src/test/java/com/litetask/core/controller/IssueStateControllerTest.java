package com.litetask.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.dto.request.CreateIssueStateRequest;
import com.litetask.core.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = IssueStateController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class IssueStateControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private IssueApplicationService issueApplicationService;

    @Test
    void createIssueState_blankName_returns400() throws Exception {
        UUID projectId = UUID.randomUUID();
        CreateIssueStateRequest request = new CreateIssueStateRequest("   ", "BACKLOG", "#8A8F98", 1000, false);

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/issue-states")
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Username", "user@example.com")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("State name")));

        verifyNoInteractions(issueApplicationService);
    }
}
