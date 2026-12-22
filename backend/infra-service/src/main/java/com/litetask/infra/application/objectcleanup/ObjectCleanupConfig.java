package com.litetask.infra.application.objectcleanup;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link ObjectCleanupProperties}. Always loaded (cheap, no DB) so the properties bean is
 * available in every context; the {@code @ConditionalOnProperty(...enabled=true)} service /
 * transaction-service / job beans decide separately whether to materialize.
 */
@Configuration
@EnableConfigurationProperties(ObjectCleanupProperties.class)
public class ObjectCleanupConfig {
}
