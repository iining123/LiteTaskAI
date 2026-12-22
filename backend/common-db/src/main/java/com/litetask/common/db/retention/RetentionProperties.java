package com.litetask.common.db.retention;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Retention policy for recoverable soft-deletes, bound to {@code litetask.retention}.
 *
 * <p>This is the single source of truth for how long a soft-deleted row is kept before it is
 * eligible for physical purge. It is consumed by {@link RetentionClock} (and, in later releases,
 * the delete / restore / purge services) together with the shared {@link java.time.Clock} so that
 * every {@code deleted_at} / {@code purge_after} value is derived from the same controllable time
 * source instead of the machine wall clock.
 *
 * <p>Purge-job-specific tuning (cron, batch size, max batches, scheduler zone) is intentionally NOT
 * here - it belongs to the purge job's own properties in a later task.
 *
 * <p>The retention {@code period} is validated to 1-365 days at startup (plan §11.1): a misconfigured
 * {@code P0D} (or a typo) would otherwise make every soft-deleted row immediately purgeable, so the
 * context fails to start instead. Test profiles may still bind an explicit valid value.
 */
@Data
@ConfigurationProperties(prefix = "litetask.retention")
public class RetentionProperties {

    /**
     * How long a soft-deleted row is retained after its {@code deleted_at} before it becomes
     * eligible for physical purge. {@code purge_after} is stamped as {@code deleted_at + period}
     * at delete time so the promised window does not drift if this value is later changed.
     * Default 30 days, matching the product's 30-day recoverable-delete guarantee. Validated to
     * 1-365 days (plan §11.1).
     */
    private Duration period = Duration.ofDays(30);

    /**
     * Fails context startup when {@code period} is outside 1-365 days (plan §11.1). Runs after
     * Spring binds the property, so a bad env var like {@code LITETASK_RETENTION_PERIOD=P0D} stops
     * the service from booting rather than making every soft-deleted row immediately purgeable.
     */
    @PostConstruct
    void validatePeriod() {
        if (period == null) {
            throw new IllegalStateException("litetask.retention.period must not be null");
        }
        if (period.toDays() < 1) {
            throw new IllegalStateException(
                    "litetask.retention.period must be at least 1 day, was: " + period);
        }
        if (period.toDays() > 365) {
            throw new IllegalStateException(
                    "litetask.retention.period must be at most 365 days, was: " + period);
        }
    }
}
