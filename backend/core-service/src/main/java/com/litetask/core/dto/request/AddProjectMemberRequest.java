package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.ProjectRole;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/projects/{projectId}/members} (add project member):
 * assigns a role to a user within a project. The target user must already be a member of the
 * parent workspace.
 */
@Schema(description = "AddProjectMemberRequest")
public record AddProjectMemberRequest(
    /** User to add as a project member; must already be a member of the parent workspace. */
    UUID userId,

    /** Role to assign: PROJECT_ADMIN, DEVELOPER, or VIEWER (defaults to VIEWER when omitted). */
    ProjectRole role
) {}
