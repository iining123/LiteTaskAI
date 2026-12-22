package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.core.domain.permission.WorkspaceRole;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/workspaces/{workspaceId}/members} (add workspace member):
 * adds a user to a workspace with a given role. The user is identified either by id or, when id
 * is omitted, by email.
 */
@Schema(description = "AddWorkspaceMemberRequest")
public record AddWorkspaceMemberRequest(
    /** User to add as a workspace member; when null, the user is resolved from email. */
    UUID userId,

    /** Email used to resolve the user when userId is not provided. */
    String email,

    /** Role to assign: OWNER, ADMIN, MEMBER, or VIEWER (defaults to MEMBER when omitted). */
    WorkspaceRole role
) {}
