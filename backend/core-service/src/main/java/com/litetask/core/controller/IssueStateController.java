package com.litetask.core.controller;

import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.dto.request.CreateIssueStateRequest;
import com.litetask.core.dto.request.UpdateIssueStateRequest;
import com.litetask.core.dto.response.IssueStateResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Project workflow-state endpoints under {@code /api/v1}: state CRUD and the soft-delete
 * trash/restore lifecycle (30-day purge window; requires PROJECT_ADMIN; default states and states
 * used by active issues cannot be deleted). States are scoped to their parent project via
 * {@code /projects/{projectId}/issue-states}. Delegates to {@link IssueApplicationService}.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
@Tag(name = "Core - Issue States", description = "Project workflow state management")
public class IssueStateController {

    private final IssueApplicationService issueApplicationService;

    @PostMapping("/projects/{projectId}/issue-states")
    @Operation(summary = "Create issue state")
    public IssueStateResponse createIssueState(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Valid @RequestBody CreateIssueStateRequest request
    ) {
        return issueApplicationService.createIssueState(projectId, request);
    }

    @PatchMapping("/issue-states/{stateId}")
    @Operation(summary = "Update issue state")
    public IssueStateResponse updateIssueState(
            @Parameter(description = "Issue state id") @PathVariable("stateId") UUID stateId,
            @Valid @RequestBody UpdateIssueStateRequest request
    ) {
        return issueApplicationService.updateIssueStateDefinition(stateId, request);
    }

    @DeleteMapping("/issue-states/{stateId}")
    @Operation(summary = "Delete issue state",
            description = "Soft-deletes the state: it disappears from the project's state list "
                    + "immediately and becomes restorable from the trash for 30 days. A repeat delete "
                    + "is idempotent. Default states and states used by active issues cannot be deleted. "
                    + "Requires PROJECT_ADMIN.")
    public void deleteIssueState(@Parameter(description = "Issue state id") @PathVariable("stateId") UUID stateId) {
        issueApplicationService.deleteIssueState(stateId);
    }

    @GetMapping("/projects/{projectId}/issue-states/trash")
    @Operation(summary = "List soft-deleted issue states (trash)",
            description = "Returns the project's recoverable soft-deleted states, newest-deleted first. "
                    + "Requires PROJECT_ADMIN; the project must be active. Each item carries the purge "
                    + "deadline and a restorable flag.")
    public PageResult<TrashItemResponse> listIssueStateTrash(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return issueApplicationService.listIssueStateTrash(projectId, page, size);
    }

    @PostMapping("/issue-states/{stateId}/restore")
    @Operation(summary = "Restore a soft-deleted issue state",
            description = "Restores a state from the trash. Allowed only while now < purge_after "
                    + "(30-day window) and when the parent project is still active. Requires "
                    + "PROJECT_ADMIN. Expired restore returns HTTP 410 Gone; a deleted project returns HTTP 409.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not a PROJECT_ADMIN"),
            @ApiResponse(responseCode = "404", description = "State not found in trash"),
            @ApiResponse(responseCode = "409", description = "Parent project is deleted (restore it first)"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public IssueStateResponse restoreIssueState(@Parameter(description = "Issue state id") @PathVariable("stateId") UUID stateId) {
        return issueApplicationService.restoreIssueState(stateId);
    }
}
