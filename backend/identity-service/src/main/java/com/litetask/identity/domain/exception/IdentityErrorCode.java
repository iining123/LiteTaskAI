package com.litetask.identity.domain.exception;

import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.web.exception.HttpStatusAware;
import org.springframework.http.HttpStatus;

/**
 * Error codes raised by identity-service. Each constant carries a domain {@code code}, a
 * client-facing {@code message}, and the {@link HttpStatus} returned to the caller.
 *
 * <p>{@link #VALIDATION_FAILED} (400001) — request validation failed, returned as 400 Bad Request.
 * <p>{@link #UNAUTHORIZED} (401001) — request lacks valid authentication, returned as 401.
 * <p>{@link #INVALID_CREDENTIALS} (401002) — email or password is incorrect, returned as 401.
 * <p>{@link #INVALID_REFRESH_TOKEN} (401002) — refresh token is unknown, revoked or expired, returned as 401.
 * <p>{@link #EXPIRED_REFRESH_TOKEN} (401003) — refresh token has expired, returned as 401.
 * <p>{@link #USER_DISABLED} (403001) — the account is disabled, returned as 403.
 * <p>{@link #USER_NOT_FOUND} (404001) — the user does not exist, returned as 404.
 * <p>{@link #EMAIL_ALREADY_EXISTS} (409001) — the email is already registered, returned as 409.
 * <p>{@link #LOGIN_LOCKED} (429001) — too many failed logins; the account is temporarily locked, returned as 429.
 * <p>{@link #INVALID_OR_EXPIRED_RESET_TOKEN} (400001) — reset token is unknown, used or expired, returned as 400.
 */
public enum IdentityErrorCode implements ErrorCode, HttpStatusAware {
    VALIDATION_FAILED(400001, "Validation failed", HttpStatus.BAD_REQUEST),
    UNAUTHORIZED(401001, "Unauthorized", HttpStatus.UNAUTHORIZED),
    INVALID_CREDENTIALS(401002, "Email or password incorrect", HttpStatus.UNAUTHORIZED),
    INVALID_REFRESH_TOKEN(401002, "Invalid refresh token", HttpStatus.UNAUTHORIZED),
    EXPIRED_REFRESH_TOKEN(401003, "Refresh token expired", HttpStatus.UNAUTHORIZED),
    USER_DISABLED(403001, "User is disabled", HttpStatus.FORBIDDEN),
    USER_NOT_FOUND(404001, "User not found", HttpStatus.NOT_FOUND),
    EMAIL_ALREADY_EXISTS(409001, "Email already registered", HttpStatus.CONFLICT),
    LOGIN_LOCKED(429001, "Too many login failures, please try again later", HttpStatus.TOO_MANY_REQUESTS),
    INVALID_OR_EXPIRED_RESET_TOKEN(400001, "Invalid or expired reset token", HttpStatus.BAD_REQUEST);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;

    IdentityErrorCode(int code, String message, HttpStatus httpStatus) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }

    @Override
    public HttpStatus getHttpStatus() {
        return httpStatus;
    }
}
