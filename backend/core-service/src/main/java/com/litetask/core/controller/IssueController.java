package com.litetask.core.controller;

import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.issue.IssueApplicationService;
import com.litetask.core.application.issue.IssueQueryService;
import com.litetask.core.dto.request.CreateIssueRequest;
import com.litetask.core.dto.request.UpdateIssueRequest;
import com.litetask.core.dto.request.UpdateIssueStateIdRequest;
import com.litetask.core.dto.request.UpdateIssueAssigneesRequest;
import com.litetask.core.dto.request.UpdateIssueLabelsRequest;
import com.litetask.core.dto.response.IssueDetailResponse;
import com.litetask.core.dto.response.IssueListItemResponse;
import com.litetask.core.dto.response.IssueActivityResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Issue endpoints under {@code /api/v1}: issue lifecycle (create/list/detail/update/soft-delete/
 * restore), paginated listing with filters and sort, state/assignee/label updates, activity
 * history, and an internal access check. Issues are scoped to their parent project via
 * {@code /projects/{projectId}/issues}. Delegates to {@link IssueApplicationService} and
 * {@link IssueQueryService}.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1")
@Tag(name = "Core - Issues", description = "Issue lifecycle, listing, assignment, labels, and activities")
public class IssueController {

    private final IssueApplicationService issueApplicationService;
    private final IssueQueryService issueQueryService;

    @PostMapping("/projects/{projectId}/issues")
    @Operation(summary = "Create issue")
    public IssueDetailResponse createIssue(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Valid @RequestBody CreateIssueRequest request
    ) {
        return issueApplicationService.createIssue(projectId, request);
    }

    @GetMapping("/projects/{projectId}/issues")
    @Operation(summary = "List project issues")
    public PageResult<IssueListItemResponse> listIssues(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Filter by state id") @RequestParam(value = "stateId", required = false) UUID stateId,
            @Parameter(description = "Filter by assignee id") @RequestParam(value = "assigneeId", required = false) UUID assigneeId,
            @Parameter(description = "Filter by label id") @RequestParam(value = "labelId", required = false) UUID labelId,
            @Parameter(description = "Filter by priority") @RequestParam(value = "priority", required = false) String priority,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword,
            @Parameter(description = "Filter by creator id") @RequestParam(value = "createdBy", required = false) UUID createdBy,
            @Parameter(description = "Due date upper bound") @RequestParam(value = "dueBefore", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueBefore,
            @Parameter(description = "Due date lower bound") @RequestParam(value = "dueAfter", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueAfter,
            @Parameter(description = "Sort expression") @RequestParam(value = "sort", required = false) String sort
    ) {
        return issueQueryService.getIssuesPage(
                projectId, stateId, assigneeId, labelId, priority, keyword,
                createdBy, dueBefore, dueAfter, page, size, sort
        );
    }

    @GetMapping("/projects/{projectId}/issues/trash")
    @Operation(summary = "List soft-deleted issues (trash)",
            description = "Returns the project's recoverable soft-deleted issues, newest-deleted first. "
                    + "Requires PROJECT_ADMIN. Each item carries the purge deadline and a restorable flag; "
                    + "expired rows remain listed (as not restorable) until the async physical purge runs.")
    public PageResult<TrashItemResponse> listIssueTrash(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        return issueQueryService.getIssueTrashPage(projectId, page, size);
    }

    @GetMapping("/issues/{issueId}")
    @Operation(summary = "Get issue detail")
    public IssueDetailResponse getIssueDetail(@Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId) {
        return issueApplicationService.getIssueDetail(issueId);
    }

    @PatchMapping("/issues/{issueId}")
    @Operation(summary = "Update issue")
    public IssueDetailResponse updateIssue(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Valid @RequestBody UpdateIssueRequest request
    ) {
        return issueApplicationService.updateIssue(issueId, request);
    }

    @DeleteMapping("/issues/{issueId}")
    @Operation(summary = "Delete issue",
            description = "Soft-deletes the issue: it disappears from normal detail/list/export/AI context "
                    + "immediately and becomes restorable from the trash for 30 days. A repeat delete is "
                    + "idempotent (does not extend the purge deadline). Physical cleanup is async and not "
                    + "triggered by this call.")
    public void deleteIssue(@Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId) {
        issueApplicationService.deleteIssue(issueId);
    }

    @PostMapping("/issues/{issueId}/restore")
    @Operation(summary = "Restore a soft-deleted issue",
            description = "Restores an issue from the trash. Allowed only while now < purge_after (30-day "
                    + "window), when the parent Project and Workspace are still active, and when the caller "
                    + "is the issue creator or a PROJECT_ADMIN. Expired restore returns HTTP 410 Gone.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not the issue creator or a PROJECT_ADMIN"),
            @ApiResponse(responseCode = "404", description = "Issue not found in trash"),
            @ApiResponse(responseCode = "409", description = "Parent project or workspace is deleted (restore it first)"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public IssueDetailResponse restoreIssue(@Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId) {
        return issueApplicationService.restoreIssue(issueId);
    }

    @PatchMapping("/issues/{issueId}/state")
    @Operation(summary = "Change issue state")
    public IssueDetailResponse updateIssueState(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Valid @RequestBody UpdateIssueStateIdRequest request
    ) {
        return issueApplicationService.updateIssueState(issueId, request.stateId());
    }

    @PatchMapping("/issues/{issueId}/assignees")
    @Operation(summary = "Replace issue assignees")
    public IssueDetailResponse updateIssueAssignees(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @RequestBody UpdateIssueAssigneesRequest request
    ) {
        return issueApplicationService.updateIssueAssignees(issueId, request.assigneeIds());
    }

    @PatchMapping("/issues/{issueId}/labels")
    @Operation(summary = "Replace issue labels")
    public IssueDetailResponse updateIssueLabels(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @RequestBody UpdateIssueLabelsRequest request
    ) {
        return issueApplicationService.updateIssueLabels(issueId, request.labelIds());
    }

    @GetMapping("/issues/{issueId}/activities")
    @Operation(summary = "List issue activities")
    public PageResult<IssueActivityResponse> listIssueActivities(
            @Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        return issueQueryService.getIssueActivities(issueId, page, size);
    }

    // --- Internal Access Check ---

    @GetMapping("/issues/{issueId}/access")
    @Operation(summary = "Check issue access")
    public boolean checkIssueAccess(@Parameter(description = "Issue id") @PathVariable("issueId") UUID issueId) {
        // This implicitly checks project membership via the application service
        issueApplicationService.getIssueDetail(issueId);
        return true;
    }
}
