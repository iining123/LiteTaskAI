package com.litetask.common.redis.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * Spring configuration that defines the shared {@link RedisTemplate} bean used across
 * the LiteTask microservices.
 *
 * <p>The template is typed {@code RedisTemplate<String, Object>}. Keys and hash keys are
 * serialized with {@link StringRedisSerializer} so they remain human-readable in Redis,
 * while values and hash values are serialized with
 * {@link GenericJackson2JsonRedisSerializer} so arbitrary objects can be persisted as
 * JSON.
 */
@Configuration
public class RedisConfig {

    /**
     * Creates the application-wide {@link RedisTemplate} bound to the given connection
     * factory.
     *
     * <p>Keys and hash keys use a {@link StringRedisSerializer}; values and hash values
     * use a {@link GenericJackson2JsonRedisSerializer}.
     *
     * @param connectionFactory the Redis connection factory provided by Spring Boot
     * @return a fully initialized {@code RedisTemplate<String, Object>}
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        
        StringRedisSerializer stringSerializer = new StringRedisSerializer();
        GenericJackson2JsonRedisSerializer jsonSerializer = new GenericJackson2JsonRedisSerializer();
        
        template.setKeySerializer(stringSerializer);
        template.setValueSerializer(jsonSerializer);
        template.setHashKeySerializer(stringSerializer);
        template.setHashValueSerializer(jsonSerializer);
        
        template.afterPropertiesSet();
        return template;
    }
}
