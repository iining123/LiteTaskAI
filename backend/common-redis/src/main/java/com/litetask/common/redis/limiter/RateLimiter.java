package com.litetask.common.redis.limiter;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import java.util.concurrent.TimeUnit;

/**
 * Redis-backed fixed-window counter rate limiter.
 *
 * <p>Each call to {@link #tryAcquire(String, int, long)} increments a counter stored at
 * the given key via Redis's atomic {@code INCR} command. The caller that observes the
 * counter reaching {@code 1} (the first request of a window) sets a time-to-live of
 * {@code periodSeconds} on the key; once the key expires the counter is gone and the
 * next increment starts a new window. A request is admitted while the accumulated count
 * stays at or below {@code maxRequests}.
 *
 * <p>The implementation is safe for concurrent use across threads and processes because
 * the counter increment and the TTL assignment happen on the Redis server rather than in
 * the JVM, so no client-side locking is required.
 */
@Component
public class RateLimiter {
    private final RedisTemplate<String, Object> redisTemplate;

    /**
     * Creates a rate limiter backed by the given Redis template.
     *
     * @param redisTemplate the Redis template used for counter increments and expiry
     */
    public RateLimiter(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * Attempts to acquire a permit for the given key within the current fixed window.
     *
     * <p>Increments the counter for {@code key}; on the first request of a window the key
     * is set to expire after {@code periodSeconds}. Returns {@code true} while the
     * accumulated count is at or below {@code maxRequests}.
     *
     * @param key the rate-limit key identifying the caller or resource being limited
     * @param maxRequests the maximum number of requests allowed per window
     * @param periodSeconds the length of the fixed window in seconds
     * @return {@code true} if the request is admitted, {@code false} if the window's
     *         limit has been reached
     */
    public boolean tryAcquire(String key, int maxRequests, long periodSeconds) {
        Long count = redisTemplate.opsForValue().increment(key);
        if (count != null && count == 1) {
            redisTemplate.expire(key, periodSeconds, TimeUnit.SECONDS);
        }
        return count != null && count <= maxRequests;
    }
}
