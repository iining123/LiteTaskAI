package com.litetask.common.security;

/**
 * Shared constants for the HTTP header names used to propagate identity and tracing
 * information between services.
 *
 * <p>Keeping these in one place ensures every microservice uses the exact same header
 * names when emitting or consuming this metadata, so e.g. a gateway service can set them
 * on an incoming request and downstream services can rely on the same literals.</p>
 */
public class AuthHeaders {
    /**
     * {@code X-User-Id} - carries the authenticated user's UUID (as a string). Emitted by
     * the gateway service on upstream requests; consumed by services that resolve the
     * current user from the request, e.g. {@link UserContextHolder}.
     */
    public static final String USER_ID = "X-User-Id";
    /**
     * {@code X-Username} - carries the authenticated user's username/email. Emitted
     * alongside {@link #USER_ID} by the gateway service.
     */
    public static final String USERNAME = "X-Username";
    /**
     * {@code X-Trace-Id} - carries a correlation id so log entries for a single request can
     * be traced across all services it passes through.
     */
    public static final String TRACE_ID = "X-Trace-Id";
    /**
     * {@code Authorization} - the standard HTTP authorization header that carries the
     * caller's credentials, typically a bearer token (see {@link #BEARER_PREFIX}).
     */
    public static final String AUTHORIZATION = "Authorization";
    /**
     * The {@code "Bearer "} prefix used on {@code Authorization} header values to mark the
     * credential as a bearer token, and stripped when the raw token is needed.
     */
    public static final String BEARER_PREFIX = "Bearer ";
}
