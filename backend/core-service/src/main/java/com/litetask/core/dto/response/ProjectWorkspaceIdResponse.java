package com.litetask.core.dto.response;

import java.util.UUID;

/**
 * A project's workspace id (internal {@code /internal/api/v1/projects/{id}/workspace-id} endpoint).
 * Used by infra-service to verify a client-supplied {@code (projectId, workspaceId)} pair matches,
 * so a Workspace A admin cannot pass a Workspace B projectId to read its trash (blocking issue:
 * cross-workspace File/Document trash authorization).
 */
public record ProjectWorkspaceIdResponse(UUID workspaceId) {
}
