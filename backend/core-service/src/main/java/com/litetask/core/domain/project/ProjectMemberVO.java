package com.litetask.core.domain.project;

import com.litetask.core.domain.permission.ProjectRole;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * View object for a project member, returned by membership queries.
 *
 * <p>Adds to {@link ProjectMemberEntity} the member's email and display name (joined from the user
 * profile / auth tables) and the membership timestamp ({@code joined_at}).
 */
@Data
public class ProjectMemberVO {
    /** Membership row id (the {@code project_members} row). */
    private UUID id;
    /** Project the user is a member of. */
    private UUID projectId;
    /** User who is a member of the project. */
    private UUID userId;
    /** Member's email address. */
    private String email;
    /** Member's display name (from the user profile, falling back to the auth user record). */
    private String displayName;
    /** Role the member holds within the project. */
    private ProjectRole role;
    /** Timestamp the user joined the project. */
    private LocalDateTime joinedAt;
}
