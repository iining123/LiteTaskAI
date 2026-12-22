package com.litetask.core.domain.permission;

/**
 * Roles a user can hold within a workspace. Stored on the {@code workspace_members} association and
 * enforced by {@link com.litetask.core.application.permission.PermissionServiceImpl}.
 */
public enum WorkspaceRole {
    /** Highest role; the only role permitted to grant or manage {@link #OWNER} membership. */
    OWNER,
    /** Can manage workspace members and settings (but not the {@link #OWNER}). */
    ADMIN,
    /** Regular workspace member who can create and work on projects. */
    MEMBER,
    /** Read-only access to the workspace and its projects. */
    VIEWER
}
