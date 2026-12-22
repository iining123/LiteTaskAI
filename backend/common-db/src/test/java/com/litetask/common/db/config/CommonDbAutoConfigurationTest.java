package com.litetask.common.db.config;

import com.litetask.common.db.BaseEntity;
import com.litetask.common.db.handler.AuditMetaObjectHandler;
import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.db.retention.RetentionProperties;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@link CommonDbAutoConfiguration} wires the shared Clock and retention beans without
 * producing duplicates, and that a user-provided Clock overrides the default and is shared by both
 * the audit handler and {@link RetentionClock}.
 */
class CommonDbAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CommonDbAutoConfiguration.class));

    @Test
    void providesSingleUtcClockAndRetentionBeansByDefault() {
        runner.run(context -> {
            // No duplicate beans (requirement #7).
            assertThat(context).hasSingleBean(Clock.class);
            assertThat(context).hasSingleBean(RetentionClock.class);
            assertThat(context).hasSingleBean(RetentionProperties.class);
            assertThat(context).hasSingleBean(AuditMetaObjectHandler.class);

            // Default Clock is UTC.
            assertThat(context.getBean(Clock.class).getZone()).isEqualTo(ZoneOffset.UTC);

            // RetentionProperties binds with the 30-day default when no property is set.
            assertThat(context.getBean(RetentionProperties.class).getPeriod()).isEqualTo(Duration.ofDays(30));
        });
    }

    @Test
    void overridingClockIsAppliedOnceAndSharedByAuditAndRetention() {
        Clock custom = Clock.fixed(Instant.parse("2025-06-01T00:00:00Z"), ZoneOffset.UTC);

        runner.withBean(Clock.class, () -> custom).run(context -> {
            // The user Clock wins (no duplicate, no default registered alongside it).
            assertThat(context).hasSingleBean(Clock.class);
            assertThat(context.getBean(Clock.class)).isSameAs(custom);

            // The retention time source uses the overridden Clock, not a wall clock.
            assertThat(context.getBean(RetentionClock.class).now()).isEqualTo(custom.instant());

            // The MyBatis audit handler uses the SAME overridden Clock - so audit timestamps and
            // lifecycle timestamps share one controllable time source.
            AuditMetaObjectHandler handler = context.getBean(AuditMetaObjectHandler.class);
            BaseEntity entity = new BaseEntity();
            handler.insertFill(SystemMetaObject.forObject(entity));
            assertThat(entity.getCreatedAt()).isEqualTo(LocalDateTime.now(custom));
            assertThat(entity.getUpdatedAt()).isEqualTo(LocalDateTime.now(custom));
        });
    }
}
