package com.litetask.common.redis.config;

import com.litetask.common.redis.limiter.RateLimiter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Auto-configuration entry point for the {@code common-redis} module.
 *
 * <p>Registers the shared Redis infrastructure so that every consuming microservice
 * inherits it without repeating the setup: {@link RedisConfig} supplies the
 * {@code RedisTemplate} bean and {@link RateLimiter} supplies the Redis-backed rate
 * limiter. This class is registered in
 * {@code META-INF/spring/...AutoConfiguration.imports}, so Spring Boot applies it
 * automatically to any service that depends on the module. It declares no beans of its
 * own.
 */
@Configuration
@Import({RedisConfig.class, RateLimiter.class})
public class CommonRedisAutoConfiguration {
}
