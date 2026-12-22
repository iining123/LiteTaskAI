package com.litetask.core.domain.user;

import lombok.Data;
import java.util.UUID;

/**
 * A user eligible to be added as a member of a workspace or project.
 * Populated by cross-schema queries joining {@code identity.users_auth}
 * and {@code core.user_profiles}.
 */
@Data
public class UserCandidateVO {
    /** UUID of the candidate user ({@code identity.users_auth.id}). */
    private UUID userId;
    /** Email address of the candidate user. */
    private String email;
    /** Display name of the candidate user, resolved from the user profile when present. */
    private String displayName;
    /** File id of the candidate user's avatar, resolved from the user profile when present. */
    private UUID avatarFileId;
    /** Account status of the candidate user (queries filter on {@code ACTIVE}). */
    private String status;
}
