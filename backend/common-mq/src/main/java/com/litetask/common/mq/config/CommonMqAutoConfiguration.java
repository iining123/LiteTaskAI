package com.litetask.common.mq.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Aggregates the shared MQ infrastructure for microservices that depend on common-mq.
 *
 * <p>Importing this configuration registers {@link RabbitConfig}, which defines the
 * common {@link RabbitConfig#messageConverter() message converter}, the shared
 * {@link RabbitConfig#mqMdcAdvice() MDC advice}, the {@code RabbitTemplate} and the
 * listener-container factory. The class itself adds no behaviour of its own.
 */
@Configuration
@Import({RabbitConfig.class})
public class CommonMqAutoConfiguration {
}
