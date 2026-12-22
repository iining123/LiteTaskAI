package com.litetask.common.web.exception;

import org.springframework.http.HttpStatus;

/**
 * Mixin interface for {@link com.litetask.common.core.exception.ErrorCode} implementations
 * that want to drive the HTTP status code surfaced by {@link GlobalExceptionHandler}.
 * <p>
 * Kept in {@code common-web} so {@code common-core} does not need to depend on
 * {@code spring-web}.
 */
public interface HttpStatusAware {
    /**
     * Returns the HTTP status that {@link GlobalExceptionHandler} should use for this error code,
     * or {@code null} to defer to the handler's default status resolution.
     *
     * @return the desired HTTP status, or {@code null} to fall back to the default mapping
     */
    HttpStatus getHttpStatus();
}
