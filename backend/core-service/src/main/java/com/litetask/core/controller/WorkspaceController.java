package com.litetask.core.controller;

import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.workspace.WorkspaceApplicationService;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.dto.request.AddWorkspaceMemberRequest;
import com.litetask.core.dto.request.CreateWorkspaceRequest;
import com.litetask.core.dto.request.UpdateWorkspaceMemberRequest;
import com.litetask.core.dto.request.UpdateWorkspaceRequest;
import com.litetask.core.dto.response.UserCandidateResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.WorkspaceDetailResponse;
import com.litetask.core.dto.response.WorkspaceMemberResponse;
import com.litetask.core.dto.response.WorkspaceResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

/**
 * Workspace endpoints under {@code /api/v1/workspaces}: workspace CRUD, the soft-delete
 * trash/restore lifecycle (30-day purge window), workspace membership management, and an internal
 * admin-access check. Permission checks are enforced via {@link PermissionService} before
 * delegation to {@link WorkspaceApplicationService}.
 */
@RestController
@RequestMapping("/api/v1/workspaces")
@Tag(name = "Core - Workspaces", description = "Workspace and workspace member management")
public class WorkspaceController {

    private final WorkspaceApplicationService workspaceApplicationService;
    private final PermissionService permissionService;

    public WorkspaceController(WorkspaceApplicationService workspaceApplicationService,
                               PermissionService permissionService) {
        this.workspaceApplicationService = workspaceApplicationService;
        this.permissionService = permissionService;
    }

    @PostMapping
    @Operation(summary = "Create workspace")
    public WorkspaceResponse createWorkspace(@RequestBody CreateWorkspaceRequest request) {
        return workspaceApplicationService.createWorkspace(request);
    }

    @GetMapping
    @Operation(summary = "List workspaces")
    public PageResult<WorkspaceResponse> listWorkspaces(
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword) {
        return workspaceApplicationService.listWorkspaces(page, size, keyword);
    }

    @GetMapping("/{workspaceId}")
    @Operation(summary = "Get workspace detail")
    public WorkspaceDetailResponse getWorkspaceDetail(@Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceMember(workspaceId, currentUserId);
        return workspaceApplicationService.getWorkspaceDetail(workspaceId);
    }

    @PatchMapping("/{workspaceId}")
    @Operation(summary = "Update workspace")
    public WorkspaceDetailResponse updateWorkspace(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @RequestBody UpdateWorkspaceRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        return workspaceApplicationService.updateWorkspace(workspaceId, request);
    }

    @DeleteMapping("/{workspaceId}")
    @Operation(summary = "Delete workspace",
            description = "Soft-deletes the workspace: it disappears from normal listings immediately "
                    + "and becomes restorable from the trash for 30 days. A repeat delete is idempotent "
                    + "(does not extend the purge deadline). Physical cleanup is async and not triggered "
                    + "by this call. Requires the workspace OWNER.")
    public void deleteWorkspace(@Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId) {
        // Authorization (OWNER) is enforced inside the service AFTER the idempotency check, so a
        // repeat delete on an already-deleted workspace returns success instead of 403.
        workspaceApplicationService.deleteWorkspace(workspaceId);
    }

    /**
     * Internal: returns {@code true} iff the caller is an OWNER/ADMIN of the workspace (403 otherwise).
     * Used by infra-service to authorize file trash/restore (plan §2.6: uploader or Workspace/Project
     * admin). The workspace must be active - {@code requireWorkspaceRole} resolves the workspace via
     * {@code selectById} (@TableLogic), so a soft-deleted workspace 403s (parent not valid).
     */
    @GetMapping("/{workspaceId}/admin-access")
    @Operation(summary = "Check workspace admin access")
    public boolean checkWorkspaceAdminAccess(@Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        return true;
    }

    @GetMapping("/trash")
    @Operation(summary = "List soft-deleted workspaces (trash)",
            description = "Returns the caller's recoverable soft-deleted workspaces (where they are an "
                    + "OWNER), newest-deleted first. Each item carries the purge deadline and a restorable "
                    + "flag; expired rows remain listed (as not restorable) until the async physical purge runs.")
    public PageResult<TrashItemResponse> listWorkspaceTrash(
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return workspaceApplicationService.listWorkspaceTrash(page, size);
    }

    @PostMapping("/{workspaceId}/restore")
    @Operation(summary = "Restore a soft-deleted workspace",
            description = "Restores a workspace from the trash. Allowed only while now < purge_after "
                    + "(30-day window) and when the caller is the workspace OWNER. Expired restore "
                    + "returns HTTP 410 Gone.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not the workspace OWNER"),
            @ApiResponse(responseCode = "404", description = "Workspace not found in trash"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public WorkspaceDetailResponse restoreWorkspace(@Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId) {
        return workspaceApplicationService.restoreWorkspace(workspaceId);
    }

    // --- Workspace Members ---

    @GetMapping("/{workspaceId}/members")
    @Operation(summary = "List workspace members")
    public PageResult<WorkspaceMemberResponse> listWorkspaceMembers(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceMember(workspaceId, currentUserId);
        return workspaceApplicationService.listWorkspaceMembers(workspaceId, page, size, keyword);
    }

    @GetMapping("/{workspaceId}/member-candidates")
    @Operation(summary = "List workspace member candidates")
    public PageResult<UserCandidateResponse> listWorkspaceMemberCandidates(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        return workspaceApplicationService.listWorkspaceMemberCandidates(workspaceId, page, size, keyword);
    }

    @PostMapping("/{workspaceId}/members")
    @Operation(summary = "Add workspace member")
    public WorkspaceMemberResponse addWorkspaceMember(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @RequestBody AddWorkspaceMemberRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        return workspaceApplicationService.addWorkspaceMember(workspaceId, request);
    }

    @PatchMapping("/{workspaceId}/members/{memberId}")
    @Operation(summary = "Update workspace member role")
    public WorkspaceMemberResponse updateWorkspaceMemberRole(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Workspace member id") @PathVariable("memberId") UUID memberId,
            @RequestBody UpdateWorkspaceMemberRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        return workspaceApplicationService.updateWorkspaceMemberRole(workspaceId, memberId, request.role());
    }

    @DeleteMapping("/{workspaceId}/members/{memberId}")
    @Operation(summary = "Remove workspace member")
    public void removeWorkspaceMember(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Workspace member id") @PathVariable("memberId") UUID memberId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN);
        workspaceApplicationService.removeWorkspaceMember(workspaceId, memberId);
    }
}
