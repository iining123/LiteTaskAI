package com.litetask.core.infrastructure.filter;

import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that populates the current-user context from gateway-emitted headers. Reads
 * {@code X-User-Id} and {@code X-Username}; when a non-blank {@code X-User-Id} is present it is
 * validated as a UUID and, on success, a {@link CurrentUser} is stored in
 * {@link UserContextHolder} for the rest of the request. Invalid or missing ids are silently
 * ignored. The thread-local context is always cleared in a {@code finally} block after the filter
 * chain runs, so state cannot leak across requests on a pooled thread.
 */
@Component
public class UserContextFilter implements Filter {

    /**
     * Parses the {@code X-User-Id} / {@code X-Username} headers, populates the
     * {@link UserContextHolder} when the id is a valid UUID, invokes the rest of the filter
     * chain, and clears the context in a {@code finally} block to avoid cross-request leakage.
     *
     * @param request  the servlet request (expected to be an {@link HttpServletRequest})
     * @param response the servlet response
     * @param chain    the filter chain to continue with
     * @throws IOException      if an I/O error occurs while processing the request
     * @throws ServletException if the chain or the filter itself throws a servlet exception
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
