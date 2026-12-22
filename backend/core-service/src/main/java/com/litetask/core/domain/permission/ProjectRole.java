package com.litetask.core.domain.permission;

/**
 * Roles a user can hold within a project. Stored on the {@code project_members} association and
 * enforced by {@link com.litetask.core.application.permission.PermissionServiceImpl}.
 */
public enum ProjectRole {
    /** Full management of the project, including its members, settings and all content. */
    PROJECT_ADMIN,
    /** Can read and write project content (e.g. issues and comments) but cannot manage the project itself. */
    DEVELOPER,
    /** Read-only access to project content. */
    VIEWER
}
