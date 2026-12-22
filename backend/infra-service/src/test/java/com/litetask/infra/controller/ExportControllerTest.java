package com.litetask.infra.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.infra.application.exportjob.ExportDownloadResult;
import com.litetask.infra.application.exportjob.ExportJobApplicationService;
import com.litetask.infra.dto.exportjob.CreateIssuesExportRequest;
import com.litetask.infra.dto.exportjob.ExportFilters;
import com.litetask.infra.dto.exportjob.ExportJobResponse;
import com.litetask.infra.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = ExportController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class ExportControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ExportJobApplicationService exportJobApplicationService;

    private static final String USER_HEADER = "X-User-Id";

    @Test
    void createIssuesExport_createsQueuedJob() throws Exception {
        UUID jobId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        ExportJobResponse resp = new ExportJobResponse(jobId, workspaceId, projectId, "QUEUED", "CSV",
                "ISSUES", 0, null, 0L, null, false, null, LocalDateTime.now(), null, null);
        when(exportJobApplicationService.createIssuesExport(any(CreateIssuesExportRequest.class))).thenReturn(resp);

        CreateIssuesExportRequest body = new CreateIssuesExportRequest(workspaceId, projectId, "CSV", ExportFilters.empty());

        mockMvc.perform(post("/api/v1/exports/issues")
                        .header(USER_HEADER, UUID.randomUUID().toString())
                        .header("X-Username", "adam@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").value(jobId.toString()))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.format").value("CSV"));

        verify(exportJobApplicationService).createIssuesExport(any(CreateIssuesExportRequest.class));
    }

    @Test
    void getExportJob_returnsStatus() throws Exception {
        UUID jobId = UUID.randomUUID();
        ExportJobResponse resp = new ExportJobResponse(jobId, UUID.randomUUID(), UUID.randomUUID(),
                "SUCCESS", "CSV", "ISSUES", 100, 42L, 42L, "issues_x.csv", true,
                null, LocalDateTime.now(), null, LocalDateTime.now());
        when(exportJobApplicationService.getExportJob(jobId)).thenReturn(resp);

        mockMvc.perform(get("/api/v1/exports/" + jobId)
                        .header(USER_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.downloadable").value(true))
                .andExpect(jsonPath("$.data.totalRows").value(42));
    }

    @Test
    void download_streamsGeneratedFile() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(exportJobApplicationService.downloadExport(jobId)).thenReturn(new ExportDownloadResult(
                new ByteArrayInputStream("Issue Key,Number\nLTS-1,1\n".getBytes()),
                "issues_x.csv", "text/csv", 27L));

        mockMvc.perform(get("/api/v1/exports/" + jobId + "/download")
                        .header(USER_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.parseMediaType("text/csv")))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("issues_x.csv")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("LTS-1,1")));
    }
}
