package com.litetask.core.application.retention;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registers {@link RetentionPurgeProperties}. The purge job, batch service and mapper are plain
 * {@code @Component}/{@code @Service}/{@code @Mapper} and auto-detected; this config exists only to
 * bind the properties.
 */
@Configuration
@EnableConfigurationProperties(RetentionPurgeProperties.class)
public class RetentionPurgeConfig {
}
