package com.litetask.common.security;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.UUID;

/**
 * Mutable data holder describing the currently authenticated caller.
 *
 * <p>Populated from the authentication headers of an incoming request (see
 * {@link AuthHeaders}) by the service entry-point filter and exposed to downstream
 * business code through {@link UserContextHolder}. Because it is backed by Lombok's
 * {@code @Data}, all fields are readable and writable via generated accessors and there is
 * both a no-args and an all-args constructor.</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CurrentUser {
    /**
     * The unique identifier of the authenticated user.
     */
    private UUID userId;
    /**
     * The user's email address; may be {@code null} if the caller only supplied a user id.
     */
    private String email;
    /**
     * The display name shown for the user in the UI; may be {@code null}.
     */
    private String displayName;
}
