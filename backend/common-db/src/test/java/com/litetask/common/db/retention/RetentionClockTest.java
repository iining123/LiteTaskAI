package com.litetask.common.db.retention;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link RetentionClock} derives {@code deleted_at} / {@code purge_after} and the
 * restore-expiry boundary from the injected {@link Clock} + {@link RetentionProperties}, using a
 * fixed Clock with no sleeping.
 */
class RetentionClockTest {

    private static final Instant DELETED_AT = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant PURGE_AFTER = Instant.parse("2026-01-31T00:00:00Z"); // +30 days

    private static RetentionProperties props(Duration period) {
        RetentionProperties p = new RetentionProperties();
        p.setPeriod(period);
        return p;
    }

    private static RetentionClock clockAt(Instant now, Duration period) {
        return new RetentionClock(Clock.fixed(now, ZoneOffset.UTC), props(period));
    }

    @Test
    void nowUsesInjectedClock() {
        RetentionClock retentionClock = clockAt(DELETED_AT, Duration.ofDays(30));
        assertEquals(DELETED_AT, retentionClock.now(),
                "now() must come from the injected Clock, not Instant.now()");
    }

    @Test
    void purgeAfterIsDeletedAtPlusRetentionPeriod() {
        RetentionClock retentionClock = clockAt(DELETED_AT, Duration.ofDays(30));
        assertEquals(PURGE_AFTER, retentionClock.purgeAfter(DELETED_AT),
                "purge_after must be deleted_at + retention period (30 days)");
    }

    @Test
    void purgeAfterFollowsConfiguredPeriod() {
        RetentionClock sevenDay = clockAt(DELETED_AT, Duration.ofDays(7));
        assertEquals(Instant.parse("2026-01-08T00:00:00Z"), sevenDay.purgeAfter(DELETED_AT),
                "purge_after must reflect a non-default retention period");
    }

    @Test
    void isRestorableStrictlyBeforePurgeAfter() {
        // now = 2026-01-15, purge_after = 2026-01-31 -> strictly before -> restorable.
        RetentionClock before = clockAt(Instant.parse("2026-01-15T00:00:00Z"), Duration.ofDays(30));
        assertTrue(before.isRestorable(PURGE_AFTER),
                "a row must be restorable strictly before its purge_after");
    }

    @Test
    void isExpiredAtPurgeAfterBoundary() {
        // now == purge_after -> expired (plan §6: 到期条件 = now >= purge_after).
        RetentionClock atBoundary = clockAt(PURGE_AFTER, Duration.ofDays(30));
        assertFalse(atBoundary.isRestorable(PURGE_AFTER),
                "a row is expired (not restorable) the instant now == purge_after");
    }

    @Test
    void isExpiredAfterPurgeAfter() {
        // now > purge_after -> expired.
        RetentionClock after = clockAt(Instant.parse("2026-02-01T00:00:00Z"), Duration.ofDays(30));
        assertFalse(after.isRestorable(PURGE_AFTER),
                "a row is expired after its purge_after");
    }
}
