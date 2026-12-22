package com.litetask.core.controller;

import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.application.project.ProjectApplicationService;
import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import com.litetask.core.dto.request.AddProjectMemberRequest;
import com.litetask.core.dto.request.CreateProjectRequest;
import com.litetask.core.dto.request.UpdateProjectMemberRequest;
import com.litetask.core.dto.request.UpdateProjectRequest;
import com.litetask.core.dto.response.IssueStateResponse;
import com.litetask.core.dto.response.ProjectDetailResponse;
import com.litetask.core.dto.response.ProjectMemberResponse;
import com.litetask.core.dto.response.ProjectResponse;
import com.litetask.core.dto.response.TrashItemResponse;
import com.litetask.core.dto.response.UserCandidateResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

/**
 * Project endpoints under {@code /api/v1}: workspace-scoped project CRUD, the soft-delete
 * trash/restore lifecycle (30-day purge window), project membership management, issue-state
 * listing, and internal access checks. Permission checks are enforced via
 * {@link PermissionService} before delegation to {@link ProjectApplicationService}.
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Core - Projects", description = "Project and project member management")
public class ProjectController {

    private final ProjectApplicationService projectApplicationService;
    private final PermissionService permissionService;

    public ProjectController(ProjectApplicationService projectApplicationService,
                             PermissionService permissionService) {
        this.projectApplicationService = projectApplicationService;
        this.permissionService = permissionService;
    }

    @GetMapping("/workspaces/{workspaceId}/projects")
    @Operation(summary = "List workspace projects")
    public PageResult<ProjectResponse> listProjects(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword,
            @Parameter(description = "Project status filter") @RequestParam(value = "status", required = false) String status) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceMember(workspaceId, currentUserId);
        return projectApplicationService.listProjects(workspaceId, page, size, keyword, status);
    }

    @PostMapping("/workspaces/{workspaceId}/projects")
    @Operation(summary = "Create project")
    public ProjectResponse createProject(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @RequestBody CreateProjectRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireWorkspaceRole(workspaceId, currentUserId, WorkspaceRole.OWNER, WorkspaceRole.ADMIN, WorkspaceRole.MEMBER);
        return projectApplicationService.createProject(workspaceId, request);
    }

    @GetMapping("/projects/{projectId}")
    @Operation(summary = "Get project detail")
    public ProjectDetailResponse getProjectDetail(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectMember(projectId, currentUserId);
        return projectApplicationService.getProjectDetail(projectId);
    }

    @PatchMapping("/projects/{projectId}")
    @Operation(summary = "Update project")
    public ProjectDetailResponse updateProject(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @RequestBody UpdateProjectRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        return projectApplicationService.updateProject(projectId, request);
    }

    @DeleteMapping("/projects/{projectId}")
    @Operation(summary = "Delete project",
            description = "Soft-deletes the project: it disappears from normal listings immediately "
                    + "and becomes restorable from the trash for 30 days. A repeat delete is idempotent "
                    + "(does not extend the purge deadline). Physical cleanup is async and not triggered "
                    + "by this call. Requires PROJECT_ADMIN.")
    public void deleteProject(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        // Authorization (PROJECT_ADMIN) is enforced inside the service AFTER the idempotency check, so
        // a repeat delete on an already-deleted project returns success instead of 403.
        projectApplicationService.deleteProject(projectId);
    }

    @GetMapping("/workspaces/{workspaceId}/projects/trash")
    @Operation(summary = "List soft-deleted projects (trash)",
            description = "Returns the workspace's recoverable soft-deleted projects, newest-deleted "
                    + "first. Requires the workspace OWNER/ADMIN (who sees every deleted project in the "
                    + "workspace), or the original PROJECT_ADMIN of a deleted project (who sees only the "
                    + "projects they administer - plan §2.6, no cross-project leak). Each item carries "
                    + "the purge deadline and a restorable flag; expired rows remain listed (as not "
                    + "restorable) until the async physical purge runs.")
    public PageResult<TrashItemResponse> listProjectTrash(
            @Parameter(description = "Workspace id") @PathVariable("workspaceId") UUID workspaceId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        // Permission (workspace OWNER/ADMIN or original PROJECT_ADMIN, parent workspace active) is
        // enforced inside the service via DeletedResourcePermissionService.
        return projectApplicationService.listProjectTrash(workspaceId, page, size);
    }

    @PostMapping("/projects/{projectId}/restore")
    @Operation(summary = "Restore a soft-deleted project",
            description = "Restores a project from the trash. Allowed only while now < purge_after "
                    + "(30-day window), when the parent Workspace is still active, and when the caller is "
                    + "the project's PROJECT_ADMIN or the workspace OWNER/ADMIN. Expired restore returns "
                    + "HTTP 410 Gone; a deleted parent workspace returns HTTP 409.")
    @ApiResponses({
            @ApiResponse(responseCode = "403", description = "Caller is not the project's PROJECT_ADMIN or the workspace OWNER/ADMIN"),
            @ApiResponse(responseCode = "404", description = "Project not found in trash"),
            @ApiResponse(responseCode = "409", description = "Parent workspace is deleted (restore it first)"),
            @ApiResponse(responseCode = "410", description = "Restore window expired (purge_after <= now)")
    })
    public ProjectDetailResponse restoreProject(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        return projectApplicationService.restoreProject(projectId);
    }

    // --- Project Members ---

    @GetMapping("/projects/{projectId}/members")
    @Operation(summary = "List project members")
    public PageResult<ProjectMemberResponse> listProjectMembers(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectMember(projectId, currentUserId);
        return projectApplicationService.listProjectMembers(projectId, page, size, keyword);
    }

    @GetMapping("/projects/{projectId}/member-candidates")
    @Operation(summary = "List project member candidates")
    public PageResult<UserCandidateResponse> listProjectMemberCandidates(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size,
            @Parameter(description = "Keyword filter") @RequestParam(value = "keyword", required = false) String keyword) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        return projectApplicationService.listProjectMemberCandidates(projectId, page, size, keyword);
    }

    @PostMapping("/projects/{projectId}/members")
    @Operation(summary = "Add project member")
    public ProjectMemberResponse addProjectMember(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @RequestBody AddProjectMemberRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        return projectApplicationService.addProjectMember(projectId, request);
    }

    @PatchMapping("/projects/{projectId}/members/{memberId}")
    @Operation(summary = "Update project member role")
    public ProjectMemberResponse updateProjectMemberRole(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Project member id") @PathVariable("memberId") UUID memberId,
            @RequestBody UpdateProjectMemberRequest request) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        return projectApplicationService.updateProjectMemberRole(projectId, memberId, request.role());
    }

    @DeleteMapping("/projects/{projectId}/members/{memberId}")
    @Operation(summary = "Remove project member")
    public void removeProjectMember(
            @Parameter(description = "Project id") @PathVariable("projectId") UUID projectId,
            @Parameter(description = "Project member id") @PathVariable("memberId") UUID memberId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        projectApplicationService.removeProjectMember(projectId, memberId);
    }

    // --- Issue States ---

    @GetMapping("/projects/{projectId}/issue-states")
    @Operation(summary = "List project issue states")
    public List<IssueStateResponse> listIssueStates(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectMember(projectId, currentUserId);
        return projectApplicationService.listIssueStates(projectId);
    }

    // --- Internal Access Check ---

    @GetMapping("/projects/{projectId}/access")
    @Operation(summary = "Check project access")
    public boolean checkProjectAccess(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectMember(projectId, currentUserId);
        return true;
    }

    /**
     * Internal: returns {@code true} iff the caller is a PROJECT_ADMIN of the project (403 otherwise).
     * Used by infra-service to authorize file trash/restore (plan §2.6: uploader or Workspace/Project
     * admin) - a regular project member must NOT be able to trash/restore another member's file.
     */
    @GetMapping("/projects/{projectId}/admin-access")
    @Operation(summary = "Check project admin access")
    public boolean checkProjectAdminAccess(@Parameter(description = "Project id") @PathVariable("projectId") UUID projectId) {
        UUID currentUserId = UserContextHolder.get().getUserId();
        permissionService.requireProjectRole(projectId, currentUserId, ProjectRole.PROJECT_ADMIN);
        return true;
    }
}
