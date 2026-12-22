package com.litetask.infra.controller;

import com.litetask.common.web.response.ApiResponse;
import com.litetask.infra.application.exportjob.ExportDownloadResult;
import com.litetask.infra.application.exportjob.ExportJobApplicationService;
import com.litetask.infra.dto.exportjob.CreateIssuesExportRequest;
import com.litetask.infra.dto.exportjob.ExportJobResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Export job endpoints.
 *
 * <ul>
 *   <li>{@code POST /api/v1/exports/issues} — creates a job (QUEUED) and publishes
 *       {@code export.issues.requested}; returns immediately without generating the file.</li>
 *   <li>{@code GET  /api/v1/exports/{id}} — job status.</li>
 *   <li>{@code GET  /api/v1/exports/{id}/download} — streams the generated file from the exports
 *       bucket (only the requester, only once the job is SUCCESS).</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/exports")
@RequiredArgsConstructor
@Tag(name = "Infra - Exports", description = "Asynchronous export job APIs")
public class ExportController {

    private final ExportJobApplicationService exportJobApplicationService;

    @PostMapping("/issues")
    @Operation(summary = "Create issue export job")
    public ApiResponse<ExportJobResponse> createIssuesExport(@Valid @RequestBody CreateIssuesExportRequest request) {
        return ApiResponse.success(exportJobApplicationService.createIssuesExport(request));
    }

    @GetMapping("/{exportJobId}")
    @Operation(summary = "Get export job status")
    public ApiResponse<ExportJobResponse> getExportJob(@Parameter(description = "Export job id") @PathVariable UUID exportJobId) {
        return ApiResponse.success(exportJobApplicationService.getExportJob(exportJobId));
    }

    @GetMapping("/{exportJobId}/download")
    @Operation(summary = "Download completed export")
    public ResponseEntity<?> downloadExport(@Parameter(description = "Export job id") @PathVariable UUID exportJobId) {
        ExportDownloadResult result = exportJobApplicationService.downloadExport(exportJobId);
        String encoded = URLEncoder.encode(result.filename(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(result.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + result.filename() + "\"; filename*=UTF-8''" + encoded)
                .body(new InputStreamResource(result.stream()));
    }
}
