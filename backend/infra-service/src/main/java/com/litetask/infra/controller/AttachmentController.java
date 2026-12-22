package com.litetask.infra.controller;

import com.litetask.common.web.response.ApiResponse;
import com.litetask.infra.application.file.FileApplicationService;
import com.litetask.infra.dto.response.FileAssetResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

/**
 * Issue-attachment endpoints under {@code /api/v1/issues}.
 *
 * <ul>
 *   <li>{@code POST /api/v1/issues/{issueId}/attachments} — uploads a file as an issue attachment
 *       (category {@code ATTACHMENT}); the caller's access to the issue is re-checked at upload time.</li>
 *   <li>{@code GET  /api/v1/issues/{issueId}/attachments} — lists the issue's non-deleted
 *       attachments, again gated on issue access.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/issues")
@RequiredArgsConstructor
@Tag(name = "Infra - Attachments", description = "Issue attachment upload and listing")
public class AttachmentController {

    private final FileApplicationService fileApplicationService;

    @PostMapping("/{issueId}/attachments")
    @Operation(summary = "Upload issue attachment")
    public ApiResponse<FileAssetResponse> uploadAttachment(
            @Parameter(description = "Issue id") @PathVariable UUID issueId,
            @Parameter(description = "Attachment file") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Workspace id") @RequestParam("workspaceId") UUID workspaceId,
            @Parameter(description = "Project id") @RequestParam("projectId") UUID projectId) {
        
        FileAssetResponse response = fileApplicationService.uploadIssueAttachment(file, workspaceId, projectId, issueId);
        return ApiResponse.success(response);
    }

    @GetMapping("/{issueId}/attachments")
    @Operation(summary = "List issue attachments")
    public ApiResponse<java.util.List<FileAssetResponse>> listAttachments(@Parameter(description = "Issue id") @PathVariable UUID issueId) {
        return ApiResponse.success(fileApplicationService.listIssueAttachments(issueId));
    }
}
