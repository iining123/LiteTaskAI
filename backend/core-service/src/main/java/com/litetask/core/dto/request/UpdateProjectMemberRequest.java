package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.ProjectRole;

/**
 * Request body for the update-project-member-role operation. Carries the new role to
 * assign to an existing project member.
 */
@Schema(description = "UpdateProjectMemberRequest")
public record UpdateProjectMemberRequest(
    /** The new role to assign; one of PROJECT_ADMIN, DEVELOPER, VIEWER. */
    ProjectRole role
) {}
