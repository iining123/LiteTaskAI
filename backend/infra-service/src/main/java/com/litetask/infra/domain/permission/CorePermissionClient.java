package com.litetask.infra.domain.permission;

import java.util.UUID;

/**
 * Cross-service permission check against core-service.
 * <p>
 * infra-service owns file metadata but not workspace/project/issue membership, so authorization for
 * bindings must delegate to core-service. The interface lets the implementation be swapped
 * (RestClient in prod, permissive for local dev) and mocked in tests.
 */
public interface CorePermissionClient {

    /** Returns {@code true} when {@code userId} is a member of {@code projectId}. */
    boolean isProjectMember(UUID projectId, UUID userId);

    /**
     * Returns {@code true} when {@code userId} is a PROJECT_ADMIN of {@code projectId} AND the project
     * (and its workspace) is active. Used to authorize file trash/restore (plan §2.6) - a regular
     * member must not trash/restore another member's file. Fail-closed (false) on any error or when
     * the parent is soft-deleted.
     */
    boolean isProjectAdmin(UUID projectId, UUID userId);

    /**
     * Returns {@code true} when {@code userId} is an OWNER/ADMIN of {@code workspaceId} AND the
     * workspace is active. Used to authorize file trash/restore (plan §2.6). Fail-closed (false) on
     * any error or when the workspace is soft-deleted.
     */
    boolean isWorkspaceAdmin(UUID workspaceId, UUID userId);

    /**
     * Returns {@code true} when {@code userId} may access {@code issueId}
     * (resolves issue → project → membership in core-service).
     */
    boolean canAccessIssue(UUID issueId, UUID userId);

    /**
     * Resolves the workspace a project belongs to (core internal {@code workspace-id} lookup),
     * regardless of soft-delete state. Used to verify a client-supplied {@code (projectId,
     * workspaceId)} pair matches, so a Workspace A admin cannot pass a Workspace B projectId to read
     * its File/Document trash (blocking issue: cross-workspace authorization). Returns {@code null}
     * on any failure or when the project does not exist (fail-closed).
     */
    UUID getProjectWorkspaceId(UUID projectId, UUID userId);
}
