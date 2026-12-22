package com.litetask.core.controller;

import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.dto.request.CreateIssueLabelRequest;
import com.litetask.core.dto.request.UpdateIssueLabelRequest;
import com.litetask.core.dto.response.IssueLabelResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * Project issue-label endpoints under {@code /api/v1}: label CRUD and the soft-delete
 * trash/restore lifecycle (30-day purge window; requires PROJECT_ADMIN/DEVELOPER). Labels are
 * scoped to their parent project via {@code /projects/{projectId}/issue-labels}. Delegates to
 * {@link IssueApplicationService}.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
@Tag(name = "Core - Issue Labels", description = "Project issue label management")
public class IssueLabelController {

    private final IssueApplicationService issueApplicationService;

    @GetMapping("/projects/{projectId}/issue-labels")
    @Operation(summary = "List project issue labels")
    public List<IssueLabelResponse> listIssueLabels(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        return issueApplicationService.listIssueLabels(projectId);
    }

    @PostMapping("/projects/{projectId}/issue-labels")
    @Operation(summary = "Create issue label")
    public IssueLabelResponse createIssueLabel(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Valid @RequestBody CreateIssueLabelRequest request
    ) {
        return issueApplicationService.createIssueLabel(projectId, request);
    }

    @PatchMapping("/issue-labels/{labelId}")
    @Operation(summary = "Update issue label")
    public IssueLabelResponse updateIssueLabel(
            @Parameter(description = "Issue label id") @PathVariable("labelId") UUID labelId,
            @Valid @RequestBody UpdateIssueLabelRequest request
    ) {
        return issueApplicationService.updateIssueLabel(labelId, request);
    }

    @DeleteMapping("/issue-labels/{labelId}")
    @Operation(summary = "Delete issue label",
            description = "Soft-deletes the label: it disappears from the project's label list and "
                    + "from issues immediately, and becomes restorable from the trash for 30 days. The "
                    + "label's issue relations are retained so restore re-shows it on its original "
                    + "issues; the label name stays reserved for the restore window. A repeat delete is "
                    + "idempotent. Requires PROJECT_ADMIN/DEVELOPER.")
    public void deleteIssueLabel(@Parameter(description = "Issue label id") @PathVariable("labelId") UUID labelId) {
        issueApplicationService.deleteIssueLabel(labelId);
    }

    @GetMapping("/projects/{projectId}/issue-labels/trash")
    @Operation(summary = "List soft-deleted issue labels (trash)",
            description = "Returns the project's recoverable soft-deleted labels, newest-deleted first. "
                    + "Requires PROJECT_ADMIN; the project must be active. Each item carries the purge "
                    + "deadline and a restorable flag.")
    public PageResult<TrashItemResponse> listIssueLabelTrash(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return issueApplicationService.listIssueLabelTrash(projectId, page, size);
    }

    @PostMapping("/issue-labels/{labelId}/restore")
    @Operation(summary = "Restore a soft-deleted issue label",
            description = "Restores a label from the trash. Allowed only while now < purge_after "
                    + "(30-day window) and when the parent project is still active. The label re-appears "
                    + "on its original issues. Requires PROJECT_ADMIN (plan §2.6). Expired restore returns "
                    + "HTTP 410 Gone; a deleted project returns HTTP 409.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not a PROJECT_ADMIN"),
            @ApiResponse(responseCode = "404", description = "Label not found in trash"),
            @ApiResponse(responseCode = "409", description = "Parent project is deleted (restore it first)"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public IssueLabelResponse restoreIssueLabel(@Parameter(description = "Issue label id") @PathVariable("labelId") UUID labelId) {
        return issueApplicationService.restoreIssueLabel(labelId);
    }
}
