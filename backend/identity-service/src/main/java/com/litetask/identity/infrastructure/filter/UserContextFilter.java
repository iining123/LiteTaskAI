package com.litetask.identity.infrastructure.filter;

import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that populates the current user from gateway-inserted headers before the request
 * reaches the downstream chain.
 *
 * <p>Reads the {@code X-User-Id} and {@code X-Username} headers set by the API gateway after it
 * authenticates the caller. {@code X-User-Id} must parse as a {@link UUID}; if it is absent, blank,
 * or invalid, no {@link CurrentUser} is set and the request proceeds as anonymous. When a valid id
 * is present, the user is stored in the request-scoped {@link UserContextHolder}. The holder is
 * always cleared in the {@code finally} block after the chain completes, so an identity is never
 * leaked to the next request handled by the same pooled thread.
 */
@Component
public class UserContextFilter implements Filter {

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
