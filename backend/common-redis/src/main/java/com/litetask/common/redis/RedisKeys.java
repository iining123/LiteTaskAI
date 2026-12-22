package com.litetask.common.redis;

/**
 * Central registry for the Redis key namespaces shared by all LiteTask microservices.
 *
 * <p>Every key follows the convention {@code <prefix>:<segment>:<segment>...}: the common
 * prefix {@value #PREFIX} scopes all keys under {@code lt:} so keys from different
 * services and contexts can coexist in a single Redis instance without collisions. Keys
 * should be assembled with {@link #buildKey(String...)} rather than by concatenating
 * strings inline, keeping the format consistent across the codebase.
 *
 * <p>This class contains only cross-cutting key infrastructure, no business logic, and
 * belongs to the {@code common-redis} module.
 */
public class RedisKeys {
    /**
     * Shared namespace prefix applied to every Redis key used by LiteTask services.
     *
     * <p>The {@code lt:} prefix (short for LiteTask) is followed by colon-separated
     * segments identifying the owning context and the entity the key refers to.
     */
    public static final String PREFIX = "lt:";
    
    /**
     * Builds a fully namespaced Redis key from the given segments.
     *
     * <p>Segments are joined with {@code ':'} and prefixed with {@link #PREFIX}; for
     * example {@code buildKey("task", "1")} yields {@code lt:task:1}.
     *
     * @param parts the colon-joined segments identifying the key's context and entity
     * @return the prefixed key string
     */
    public static String buildKey(String... parts) {
        return PREFIX + String.join(":", parts);
    }
}
