package com.litetask.ai.infrastructure.quota;

import com.litetask.ai.config.SseStreamProperties;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Per-user AI quota and SSE concurrency tracking, all backed by Redis counters.
 * <p>
 * Keys:
 * <ul>
 *   <li>Daily quota:               {@code litetask:ai:quota:{userId}:{yyyymmdd}} (TTL 25h)</li>
 *   <li>SSE concurrency (user):    {@code litetask:ai:sse:concurrency:user:{userId}}</li>
 *   <li>SSE concurrency (ws):      {@code litetask:ai:sse:concurrency:ws:{workspaceId}}</li>
 *   <li>SSE concurrency (project): {@code litetask:ai:sse:concurrency:project:{projectId}}</li>
 * </ul>
 *
 * <p>SSE concurrency uses Lua scripts so {@code INCR + over-cap rollback} and
 * {@code DECR + DEL when zero} both happen atomically. Without that, two callers can race
 * between a DECR-to-0 and a DEL/INCR-to-1 and silently exceed the cap. Both scripts also
 * refresh the TTL on every successful acquire so a leaked slot self-heals after the
 * configured inactivity window.</p>
 */
@Slf4j
@Component
public class AiQuotaService {

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * Atomic acquire: INCR, check cap, optionally DECR back if over-cap, then set TTL.
     * Returns the new counter value, or -1 when the call was rejected (over cap).
     * <p>
     * Wrapping INCR + cap-check + rollback in a single round trip guarantees that two
     * over-cap attempts cannot both succeed because they read between each other's INCR
     * and DECR. KEYS[1] = key, ARGV[1] = limit (>0), ARGV[2] = TTL seconds (>=0).
     */
    private static final RedisScript<Long> SSE_ACQUIRE_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('INCR', KEYS[1]) "
                    + "local cap = tonumber(ARGV[1]) "
                    + "if cap > 0 and v > cap then "
                    + "  redis.call('DECR', KEYS[1]) "
                    + "  return -1 "
                    + "end "
                    + "local ttl = tonumber(ARGV[2]) "
                    + "if ttl > 0 then redis.call('EXPIRE', KEYS[1], ttl) end "
                    + "return v",
            Long.class);

    /**
     * Atomic release: DECR; if the result is at-or-below zero, DEL the key. Without the
     * DEL we'd accumulate dead {@code 0} keys; without atomicity, an old release racing a
     * fresh acquire would delete a brand-new slot. KEYS[1] = key.
     */
    private static final RedisScript<Long> SSE_RELEASE_SCRIPT = new DefaultRedisScript<>(
            "local v = redis.call('DECR', KEYS[1]) "
                    + "if v <= 0 then redis.call('DEL', KEYS[1]); return 0 end "
                    + "return v",
            Long.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ModelProperties modelProperties;
    private final SseStreamProperties sseStreamProperties;

    public AiQuotaService(StringRedisTemplate stringRedisTemplate,
                          ModelProperties modelProperties,
                          SseStreamProperties sseStreamProperties) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.modelProperties = modelProperties;
        this.sseStreamProperties = sseStreamProperties;
    }

    /**
     * Atomically reserves one daily quota slot. Throws {@link BizException} when exceeded.
     * Returns the new usage count after this call.
     */
    public long acquire(UUID userId) {
        String key = key(userId, LocalDate.now());
        Long count = stringRedisTemplate.opsForValue().increment(key);
        if (count == null) {
            // Redis unavailable - fail-open with a warning so the AI feature still works in dev.
            log.warn("ai quota redis increment returned null, fail-open. userId={}", userId);
            return 0;
        }
        if (count == 1L) {
            stringRedisTemplate.expire(key, 25, TimeUnit.HOURS);
        }
        long quota = modelProperties.getDailyQuotaPerUser();
        if (quota > 0 && count > quota) {
            throw new BizException(AiErrorCode.AI_QUOTA_EXCEEDED);
        }
        return count;
    }

    /**
     * Returns the caller's daily quota usage counter for today, {@code 0} when no quota key
     * exists for today yet.
     *
     * @param userId the user whose usage is read
     * @return current daily usage count
     */
    public long currentUsage(UUID userId) {
        String key = key(userId, LocalDate.now());
        String raw = stringRedisTemplate.opsForValue().get(key);
        return raw == null ? 0 : Long.parseLong(raw);
    }

    /**
     * Reserve one SSE concurrency slot for the user, plus any configured workspace and
     * project slots. All-or-nothing: a partial failure rolls back already-acquired slots
     * before throwing {@link AiErrorCode#AI_SSE_CONCURRENCY_EXCEEDED}.
     * <p>
     * The returned {@link SseSlotReservation} carries which keys were taken. Pass it to
     * {@link #releaseSseSlots(SseSlotReservation)} from every terminal SSE callback so
     * the counters cannot leak.
     */
    public SseSlotReservation acquireSseSlots(UUID userId, UUID workspaceId, UUID projectId) {
        if (userId == null) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
        long ttlSeconds = ttlSeconds();

        // Build the (key, cap) plan in scope order: user -> workspace -> project.
        // We acquire in this order and roll back in reverse.
        List<String> acquiredKeys = new ArrayList<>(3);
        try {
            acquireOne(sseUserKey(userId),
                    sseStreamProperties.getMaxConcurrentPerUser(), ttlSeconds, acquiredKeys);
            if (workspaceId != null && sseStreamProperties.getMaxConcurrentPerWorkspace() > 0) {
                acquireOne(sseWorkspaceKey(workspaceId),
                        sseStreamProperties.getMaxConcurrentPerWorkspace(), ttlSeconds, acquiredKeys);
            }
            if (projectId != null && sseStreamProperties.getMaxConcurrentPerProject() > 0) {
                acquireOne(sseProjectKey(projectId),
                        sseStreamProperties.getMaxConcurrentPerProject(), ttlSeconds, acquiredKeys);
            }
        } catch (BizException ex) {
            // Roll back any already-acquired slots in reverse order before propagating.
            rollbackAcquired(acquiredKeys);
            throw ex;
        }
        return new SseSlotReservation(userId, workspaceId, projectId, List.copyOf(acquiredKeys));
    }

    /**
     * Release every counter recorded in the reservation. Idempotent and exception-safe:
     * a Redis blip on one release does not block the others.
     */
    public void releaseSseSlots(SseSlotReservation reservation) {
        if (reservation == null) {
            return;
        }
        // Reverse order keeps the audit trail in scope (project -> workspace -> user).
        List<String> keys = new ArrayList<>(reservation.acquiredKeys());
        Collections.reverse(keys);
        for (String key : keys) {
            try {
                stringRedisTemplate.execute(SSE_RELEASE_SCRIPT, Collections.singletonList(key));
            } catch (RuntimeException ex) {
                // Never fail the caller on a release path - a leaked slot self-heals via TTL.
                log.warn("sse concurrency release failed key={} message={}", key, ex.getMessage());
            }
        }
    }

    /**
     * Returns the user's current SSE concurrency counter, {@code 0} when no slot is held.
     *
     * @param userId the user whose in-flight stream count is read
     */
    public long currentSseConcurrency(UUID userId) {
        String raw = stringRedisTemplate.opsForValue().get(sseUserKey(userId));
        return raw == null ? 0 : Long.parseLong(raw);
    }

    private void acquireOne(String key, int cap, long ttlSeconds, List<String> acquiredKeys) {
        Long result;
        try {
            result = stringRedisTemplate.execute(SSE_ACQUIRE_SCRIPT,
                    Collections.singletonList(key),
                    Long.toString(cap), Long.toString(ttlSeconds));
        } catch (RuntimeException ex) {
            // Redis unavailable - fail-open. We deliberately do NOT track this key for
            // release: if Redis comes back later, there is nothing to decrement.
            log.warn("sse concurrency acquire failed, fail-open. key={} message={}", key, ex.getMessage());
            return;
        }
        if (result != null && result < 0) {
            throw new BizException(AiErrorCode.AI_SSE_CONCURRENCY_EXCEEDED);
        }
        // result == null only if the script returned nil (unexpected) - treat as fail-open
        // and don't track for release, same as a Redis exception.
        if (result == null) {
            log.warn("sse concurrency acquire returned null, fail-open. key={}", key);
            return;
        }
        acquiredKeys.add(key);
    }

    private void rollbackAcquired(List<String> acquiredKeys) {
        // Iterate in reverse so the rollback order matches release order.
        for (int i = acquiredKeys.size() - 1; i >= 0; i--) {
            String key = acquiredKeys.get(i);
            try {
                stringRedisTemplate.execute(SSE_RELEASE_SCRIPT, Collections.singletonList(key));
            } catch (RuntimeException ignored) {
                // Best effort - if Redis is down, the TTL safety net cleans up.
            }
        }
    }

    private long ttlSeconds() {
        Duration ttl = sseStreamProperties.getConcurrencyTtl();
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return 0L;
        }
        return ttl.getSeconds();
    }

    private static String key(UUID userId, LocalDate day) {
        return "litetask:ai:quota:" + userId + ":" + day.format(DAY_FMT);
    }

    private static String sseUserKey(UUID userId) {
        return "litetask:ai:sse:concurrency:user:" + userId;
    }

    private static String sseWorkspaceKey(UUID workspaceId) {
        return "litetask:ai:sse:concurrency:ws:" + workspaceId;
    }

    private static String sseProjectKey(UUID projectId) {
        return "litetask:ai:sse:concurrency:project:" + projectId;
    }

    /**
     * Tracks which Redis keys were actually acquired during a multi-scope reservation.
     * Storing the resolved keys (not just the IDs) keeps {@link #releaseSseSlots} simple
     * and makes fail-open scopes trivially distinguishable from acquired ones.
     */
    public record SseSlotReservation(UUID userId,
                                     UUID workspaceId,
                                     UUID projectId,
                                     List<String> acquiredKeys) {
        public SseSlotReservation {
            Objects.requireNonNull(acquiredKeys, "acquiredKeys");
        }
    }
}
