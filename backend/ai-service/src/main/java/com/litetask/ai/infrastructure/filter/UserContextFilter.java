package com.litetask.ai.infrastructure.filter;

import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Reads X-User-Id / X-Username headers (set by gateway-service) and pushes a
 * {@link CurrentUser} into the thread-local context. Also enriches MDC with userId.
 */
@Component
public class UserContextFilter implements Filter {

    /**
     * Populates {@link UserContextHolder} and the {@code userId} MDC entry from the
     * {@code X-User-Id}/{@code X-Username} headers when present (a malformed UUID is ignored),
     * then restores both in a {@code finally} block so no thread-local state leaks across
     * requests or exceptions.
     */
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;
        String userIdHeader = httpRequest.getHeader("X-User-Id");
        String usernameHeader = httpRequest.getHeader("X-Username");

        if (userIdHeader != null && !userIdHeader.trim().isEmpty()) {
            try {
                UUID userId = UUID.fromString(userIdHeader.trim());
                UserContextHolder.set(new CurrentUser(userId, usernameHeader, null));
                MDC.put("userId", userId.toString());
            } catch (IllegalArgumentException ignored) {
                // ignore malformed UUID
            }
        }

        try {
            chain.doFilter(request, response);
        } finally {
            UserContextHolder.clear();
            MDC.remove("userId");
        }
    }
}
