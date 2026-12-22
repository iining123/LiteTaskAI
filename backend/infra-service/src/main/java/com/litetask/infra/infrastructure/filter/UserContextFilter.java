package com.litetask.infra.infrastructure.filter;

import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that populates the per-request current-user context from the gateway headers
 * {@code X-User-Id} and {@code X-Username}.
 * <p>
 * When {@code X-User-Id} is present and parses as a {@link UUID}, a {@link CurrentUser} is built
 * ({@code X-Username} is taken as-is and may be {@code null}) and stored in {@link UserContextHolder}
 * for the duration of the request. A blank/absent {@code X-User-Id} or a malformed UUID is silently
 * ignored, so downstream code must tolerate a missing user context. The holder is always cleared in a
 * {@code finally} block once the filter chain returns, so one request's user never leaks into the next
 * on a pooled thread.
 */
@Component
public class UserContextFilter implements Filter {

    /**
     * Reads the {@code X-User-Id} / {@code X-Username} gateway headers, populates the current-user
     * context when the id is a valid {@link UUID}, and clears the context in {@code finally} once the
     * filter chain completes.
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
                CurrentUser currentUser = new CurrentUser(userId, usernameHeader, null);
                UserContextHolder.set(currentUser);
            } catch (IllegalArgumentException e) {
                // Ignore invalid UUID from header
            }
        }

        try {
            chain.doFilter(request, response);
        } finally {
            UserContextHolder.clear();
        }
    }
}
