package com.litetask.core.infrastructure.cache;

import com.litetask.common.redis.RedisKeys;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.UUID;

/**
 * Redis-backed cache of a user's effective role within a workspace and within a project. Roles
 * are stored under composite keys ({@code perm:workspace:{id}:user:{id}} and
 * {@code perm:project:{id}:user:{id}}, built via {@link RedisKeys#buildKey}) with a 1-hour TTL
 * ({@link #CACHE_TTL}); a missing role is cached as {@link #NONE_ROLE} so cache misses are also
 * cached rather than re-queried. Entries are invalidated via {@link #evictWorkspaceRole} /
 * {@link #evictProjectRole} whenever membership or role changes, so the next read re-fetches the
 * fresh role from the database.
 */
@Component
public class PermissionCache {

    private final RedisTemplate<String, Object> redisTemplate;
    private static final Duration CACHE_TTL = Duration.ofHours(1);
    public static final String NONE_ROLE = "NONE";

    public PermissionCache(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    private String getWorkspaceKey(UUID workspaceId, UUID userId) {
        return RedisKeys.buildKey("perm", "workspace", workspaceId.toString(), "user", userId.toString());
    }

    private String getProjectKey(UUID projectId, UUID userId) {
        return RedisKeys.buildKey("perm", "project", projectId.toString(), "user", userId.toString());
    }

    public String getWorkspaceRole(UUID workspaceId, UUID userId) {
        Object val = redisTemplate.opsForValue().get(getWorkspaceKey(workspaceId, userId));
        return val != null ? val.toString() : null;
    }

    /**
     * Caches {@code role} under the workspace key for {@link #CACHE_TTL}; a {@code null} role is
     * stored as {@link #NONE_ROLE} so the absence of a membership is cached too.
     */
    public void setWorkspaceRole(UUID workspaceId, UUID userId, String role) {
        String cacheVal = role != null ? role : NONE_ROLE;
        redisTemplate.opsForValue().set(getWorkspaceKey(workspaceId, userId), cacheVal, CACHE_TTL);
    }

    public void evictWorkspaceRole(UUID workspaceId, UUID userId) {
        redisTemplate.delete(getWorkspaceKey(workspaceId, userId));
    }

    public String getProjectRole(UUID projectId, UUID userId) {
        Object val = redisTemplate.opsForValue().get(getProjectKey(projectId, userId));
        return val != null ? val.toString() : null;
    }

    /**
     * Caches {@code role} under the project key for {@link #CACHE_TTL}; a {@code null} role is
     * stored as {@link #NONE_ROLE} so the absence of a membership is cached too.
     */
    public void setProjectRole(UUID projectId, UUID userId, String role) {
        String cacheVal = role != null ? role : NONE_ROLE;
        redisTemplate.opsForValue().set(getProjectKey(projectId, userId), cacheVal, CACHE_TTL);
    }

    public void evictProjectRole(UUID projectId, UUID userId) {
        redisTemplate.delete(getProjectKey(projectId, userId));
    }
}
