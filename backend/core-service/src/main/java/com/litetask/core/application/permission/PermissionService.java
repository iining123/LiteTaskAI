package com.litetask.core.application.permission;

import com.litetask.core.domain.permission.ProjectRole;
import com.litetask.core.domain.permission.WorkspaceRole;
import java.util.UUID;

/**
 * Authorization boundary for role-based access control (RBAC) in core-service. Controllers and
 * application services call the {@code require*} methods to enforce membership/role checks
 * (throwing {@link com.litetask.common.core.exception.BizException} with
 * {@code CoreErrorCode.FORBIDDEN} on denial) and the boolean methods to make read/write
 * capability decisions. All checks are fail-closed: a user with no resolvable membership or
 * role, or a target resource that is missing or soft-deleted, is not permitted. The
 * {@link PermissionServiceImpl} implementation is backed by {@link PermissionCache}; callers
 * that mutate memberships or roles must evict the affected cache entries so stale grants or
 * denials are not served.
 */
public interface PermissionService {
    /** Ensures {@code userId} is an active member of {@code workspaceId}; fails closed
     *  (FORBIDDEN) otherwise, including when the workspace is missing or soft-deleted. */
    void requireWorkspaceMember(UUID workspaceId, UUID userId);
    /** Ensures {@code userId} holds one of the given {@code roles} in {@code workspaceId}.
     *  Throws FORBIDDEN when the user is not a member, or when their role matches none of
     *  {@code roles}. */
    void requireWorkspaceRole(UUID workspaceId, UUID userId, WorkspaceRole... roles);
    /** Ensures {@code userId} is an active member of {@code projectId}; fails closed
     *  (FORBIDDEN) otherwise, including when the project or its parent workspace is missing
     *  or soft-deleted. */
    void requireProjectMember(UUID projectId, UUID userId);
    /** Ensures {@code userId} holds one of the given {@code roles} in {@code projectId}.
     *  Throws FORBIDDEN when the user is not a member, or when their role matches none of
     *  {@code roles}. */
    void requireProjectRole(UUID projectId, UUID userId, ProjectRole... roles);
    /** True when {@code userId} has any resolvable role in an active {@code projectId} (parent
     *  workspace also active); false otherwise. */
    boolean canReadProject(UUID projectId, UUID userId);
    /** True when {@code userId} is a {@link ProjectRole#PROJECT_ADMIN} or
     *  {@link ProjectRole#DEVELOPER} of {@code projectId}; false otherwise (including when the
     *  project or its parent workspace is missing or soft-deleted). */
    boolean canWriteIssue(UUID projectId, UUID userId);

    /**
     * True when {@code userId} is a PROJECT_ADMIN of an ACTIVE {@code projectId} (parent workspace
     * also active). Used by the trash listings (plan §2.6) to decide all-vs-own scoping: an admin
     * sees every deleted item in the scope, a regular member sees only their own. Fail-closed (false)
     * on a deleted parent - a deleted project's trash is not surfaced.
     */
    boolean isProjectAdmin(UUID projectId, UUID userId);
}
