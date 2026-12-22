package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.WorkspaceRole;

/**
 * Request body for the update-workspace-member-role operation. Carries the new role to
 * assign to an existing workspace member.
 */
@Schema(description = "UpdateWorkspaceMemberRequest")
public record UpdateWorkspaceMemberRequest(
    /** The new role to assign; one of OWNER, ADMIN, MEMBER, VIEWER. */
    WorkspaceRole role
) {}
