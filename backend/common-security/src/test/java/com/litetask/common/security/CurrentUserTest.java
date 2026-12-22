package com.litetask.common.security;

import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

public class CurrentUserTest {

    @Test
    public void testCurrentUserAndHeaders() {
        CurrentUser user = new CurrentUser();
        UUID id = UUID.randomUUID();
        user.setUserId(id);
        user.setEmail("test@test.com");
        user.setDisplayName("Test User");

        assertEquals(id, user.getUserId());
        assertEquals("test@test.com", user.getEmail());
        assertEquals("Test User", user.getDisplayName());

        assertEquals("X-User-Id", AuthHeaders.USER_ID);
        assertEquals("Authorization", AuthHeaders.AUTHORIZATION);
    }

    @Test
    public void testUserContext() {
        CurrentUser user = new CurrentUser(UUID.randomUUID(), "test@test.com", "Tester");
        UserContextHolder.set(user);
        assertEquals(user, UserContextHolder.get());
        
        UserContextHolder.clear();
        assertNull(UserContextHolder.get());
    }

    @Test
    public void testJwtTokenProvider() {
        String secret = "super-secret-key-that-is-at-least-thirty-two-bytes-long";
        long expiration = 3600000; // 1 hour
        JwtTokenProvider provider = new JwtTokenProvider(secret, expiration);

        UUID userId = UUID.randomUUID();
        String token = provider.generateToken(userId, "adam@example.com", "Adam");
        assertNotNull(token);
        assertTrue(provider.validateToken(token));

        Claims claims = provider.parseToken(token);
        assertEquals(userId.toString(), claims.getSubject());
        assertEquals("adam@example.com", claims.get("email"));
        assertEquals("Adam", claims.get("displayName"));
    }
}
