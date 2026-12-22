package com.litetask.common.redis;

import com.litetask.common.redis.limiter.RateLimiter;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

public class RedisKeysTest {

    @Test
    public void testBuildKey() {
        String key = RedisKeys.buildKey("user", "123");
        assertEquals("lt:user:123", key);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testRateLimiter() {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        ValueOperations<String, Object> valueOperations = mock(ValueOperations.class);
        
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment("test-key")).thenReturn(1L);

        RateLimiter limiter = new RateLimiter(redisTemplate);
        boolean allowed = limiter.tryAcquire("test-key", 2, 10);
        
        assertTrue(allowed);
        verify(redisTemplate, times(1)).expire("test-key", 10, java.util.concurrent.TimeUnit.SECONDS);
    }
}
