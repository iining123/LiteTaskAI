package com.litetask.common.db.config;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.db.retention.RetentionProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

import java.time.Clock;

/**
 * Wires the shared {@link Clock} and the retention time source.
 *
 * <p>The {@code Clock} bean is the single time source for BOTH recoverable-delete lifecycle fields
 * ({@code deleted_at} / {@code purge_after}, via {@link RetentionClock}) and MyBatis audit fields
 * ({@code created_at} / {@code updated_at}, via {@code AuditMetaObjectHandler}). Unifying them on
 * one Clock means a test (or module) can freeze time once and assert audit + retention boundaries
 * together, instead of the retention time being controllable while the audit time still follows the
 * machine wall clock.
 *
 * <p>The default Clock is {@link Clock#systemUTC()}. Tests and business modules may override it by
 * defining their own {@link Clock} bean - this one is {@link ConditionalOnMissingBean}, so a
 * user-provided Clock wins and no duplicate bean is registered.
 */
@Configuration
@EnableConfigurationProperties(RetentionProperties.class)
public class RetentionClockConfig {

    @Bean
    @ConditionalOnMissingBean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public RetentionClock retentionClock(Clock clock, RetentionProperties properties) {
        return new RetentionClock(clock, properties);
    }
}
