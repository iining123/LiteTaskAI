package com.litetask.common.db.retention;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Shared, injectable time source for the recoverable-delete lifecycle.
 *
 * <p>Wraps the single {@link Clock} bean (see {@code RetentionClockConfig}) together with
 * {@link RetentionProperties} so that delete / restore / purge services compute {@code deleted_at}
 * and {@code purge_after} from one controllable instant. Services MUST inject this (or the
 * {@link Clock} bean directly) and MUST NOT call {@code Instant.now()} / {@code LocalDateTime.now()}
 * / {@code new Clock()} ad hoc - that would desync retention time from MyBatis audit time and make
 * boundary tests non-deterministic.
 *
 * <p>Lifecycle semantics (see planned/litetask-30-day-delete-retention-vibe-coding-plan.md §6):
 * <ul>
 *   <li>delete: {@code deleted_at = now()}, {@code purge_after = purgeAfter(deleted_at)}</li>
 *   <li>restore allowed while {@code now() < purge_after} (strictly before)</li>
 *   <li>expired (not restorable) once {@code now() >= purge_after}</li>
 * </ul>
 */
public class RetentionClock {

    private final Clock clock;
    private final RetentionProperties properties;

    public RetentionClock(Clock clock, RetentionProperties properties) {
        this.clock = clock;
        this.properties = properties;
    }

    /**
     * The current instant from the shared Clock (UTC in production). Use for {@code deleted_at} and
     * for restore-time / purge-time comparisons.
     */
    public Instant now() {
        return clock.instant();
    }

    /**
     * The current instant as a UTC {@link LocalDateTime}, derived from the SAME shared Clock as
     * {@link #now()}. Use for the legacy timezone-less {@code TIMESTAMP} audit columns
     * ({@code updated_at}) written alongside lifecycle fields, so audit time and retention time
     * stay in sync under one controllable time source (matching
     * {@code AuditMetaObjectHandler}'s {@code LocalDateTime.now(clock)}).
     */
    public LocalDateTime nowLocal() {
        return LocalDateTime.now(clock);
    }

    /**
     * The physical-purge deadline for a row deleted at {@code deletedAt}:
     * {@code deletedAt + retention period}. The period is fixed at delete time so the promised
     * window does not drift if {@link RetentionProperties#getPeriod()} is later changed.
     */
    public Instant purgeAfter(Instant deletedAt) {
        return deletedAt.plus(properties.getPeriod());
    }

    /**
     * Whether a row with the given {@code purgeAfter} deadline is still restorable. A row is
     * restorable strictly before its deadline and expired at-or-after it (plan §6: restore allowed
     * while {@code now < purge_after}, expired once {@code now >= purge_after}).
     */
    public boolean isRestorable(Instant purgeAfter) {
        return now().isBefore(purgeAfter);
    }
}
