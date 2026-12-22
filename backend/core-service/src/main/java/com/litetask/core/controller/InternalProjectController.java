package com.litetask.core.controller;

import com.litetask.core.dto.response.ProjectWorkspaceIdResponse;
import com.litetask.core.infrastructure.mapper.ProjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Internal project endpoints (service-to-service, no gateway route). Currently exposes the
 * project -> workspace-id lookup infra-service uses to verify a client-supplied
 * {@code (projectId, workspaceId)} pair matches, so a Workspace A admin cannot pass a Workspace B
 * projectId to read its File/Document trash (blocking issue: cross-workspace authorization).
 */
@RestController
@RequestMapping("/internal/api/v1/projects")
@Tag(name = "Core - Internal Projects", description = "Internal project lookups (service-to-service)")
public class InternalProjectController {

    private final ProjectMapper projectMapper;

    public InternalProjectController(ProjectMapper projectMapper) {
        this.projectMapper = projectMapper;
    }

    @GetMapping("/{projectId}/workspace-id")
    @Operation(summary = "Resolve a project's workspace id",
            description = "Returns the workspace a project belongs to, regardless of soft-delete state. "
                    + "Used by infra-service to verify a (projectId, workspaceId) pair. Returns 404 when "
                    + "the project does not exist.")
    public ProjectWorkspaceIdResponse getWorkspaceId(@PathVariable("projectId") UUID projectId) {
        UUID workspaceId = projectMapper.selectWorkspaceIdById(projectId);
        if (workspaceId == null) {
            throw new com.litetask.common.core.exception.BizException(
                    com.litetask.core.domain.exception.CoreErrorCode.RESOURCE_NOT_FOUND, "Project not found");
        }
        return new ProjectWorkspaceIdResponse(workspaceId);
    }
}
