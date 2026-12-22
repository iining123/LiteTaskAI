package com.litetask.core.domain.project;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * View object for a project as seen by the calling user, returned by workspace project listings.
 *
 * <p>Adds to {@link ProjectEntity} the caller's role ({@code userRole}, taken from the caller's
 * {@code project_members} row) and the project creation timestamp.
 */
@Data
public class ProjectWithRoleVO {
    /** Project id. */
    private UUID id;
    /** Workspace the project belongs to. */
    private UUID workspaceId;
    /** Project name. */
    private String name;
    /** Short unique identifier for the project. */
    private String identifier;
    /** Project description. */
    private String description;
    /** Project status. */
    private String status;
    /** Icon file reference (infra-service file id), if set. */
    private UUID iconFileId;
    /** Role of the calling user within the project. */
    private String userRole;
    /** Project creation timestamp. */
    private LocalDateTime createdAt;
}
