package com.litetask.common.db.retention;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RetentionProperties#validatePeriod()} startup guard (plan §11.1): the retention period is
 * clamped to 1-365 days so a misconfigured {@code P0D} cannot make every soft-deleted row
 * immediately purgeable.
 */
class RetentionPropertiesTest {

    @Test
    void defaultPeriod_isValid() {
        assertThatCode(() -> new RetentionProperties().validatePeriod()).doesNotThrowAnyException();
    }

    @Test
    void periodWithinRange_isValid() {
        RetentionProperties p = new RetentionProperties();
        p.setPeriod(Duration.ofDays(1));
        assertThatCode(p::validatePeriod).doesNotThrowAnyException();
        p.setPeriod(Duration.ofDays(365));
        assertThatCode(p::validatePeriod).doesNotThrowAnyException();
    }

    @Test
    void periodBelowOneDay_isRejected() {
        RetentionProperties p = new RetentionProperties();
        p.setPeriod(Duration.ZERO);
        assertThatThrownBy(p::validatePeriod)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 1 day");
    }

    @Test
    void periodAbove365Days_isRejected() {
        RetentionProperties p = new RetentionProperties();
        p.setPeriod(Duration.ofDays(366));
        assertThatThrownBy(p::validatePeriod)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at most 365 days");
    }
}
