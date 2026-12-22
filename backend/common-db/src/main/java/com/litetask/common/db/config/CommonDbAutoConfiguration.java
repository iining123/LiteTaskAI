package com.litetask.common.db.config;

import com.litetask.common.db.handler.AuditMetaObjectHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Entry-point auto-configuration for the common-db persistence stack.
 *
 * <p>Aggregates the shared MyBatis-Plus support so consuming microservices opt in with a single
 * import: {@link MybatisPlusConfig} (pagination interceptor + {@link com.litetask.common.db.handler.UuidTypeHandler}
 * registration), {@link AuditMetaObjectHandler} (audit-field autofill), and {@link RetentionClockConfig}
 * (the shared {@link java.time.Clock} and retention time source).
 */
@Configuration
@Import({MybatisPlusConfig.class, AuditMetaObjectHandler.class, RetentionClockConfig.class})
public class CommonDbAutoConfiguration {
}
