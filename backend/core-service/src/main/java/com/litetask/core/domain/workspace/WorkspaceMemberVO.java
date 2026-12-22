package com.litetask.core.domain.workspace;

import com.litetask.core.domain.permission.WorkspaceRole;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Workspace membership view enriched with the member's user details.
 *
 * <p>Built by joining {@code core.workspace_members} with {@code identity.users_auth} and
 * {@code core.user_profiles}; adds the member's email, display name and avatar alongside the
 * membership row, and exposes {@code joined_at} (a rename of the membership's {@code created_at}).
 */
@Data
public class WorkspaceMemberVO {
    /** Membership row id ({@code workspace_members.id}). */
    private UUID id;
    /** Id of the workspace the membership belongs to. */
    private UUID workspaceId;
    /** Id of the member user. */
    private UUID userId;
    /** Email of the member, from {@code identity.users_auth}. */
    private String email;
    /** Display name of the member, resolved from the user profile when present. */
    private String displayName;
    /** Avatar file id of the member, from the user profile when present. */
    private UUID avatarFileId;
    /** Role of the member within the workspace. */
    private WorkspaceRole role;
    /** When the user joined the workspace ({@code workspace_members.created_at}). */
    private LocalDateTime joinedAt;
}
