package com.litetask.infra.domain.exception;

import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.web.exception.HttpStatusAware;
import org.springframework.http.HttpStatus;

/**
 * infra-service business error codes. Use a distinct range from core-service so logs/responses
 * can be attributed to the right service.
 *
 * <p>Implements {@link HttpStatusAware} so a code can declare the exact HTTP status surfaced by the
 * shared {@code GlobalExceptionHandler}. The default {@link #getHttpStatus()} returns {@code null}
 * (falls back to the business-code prefix mapping); only codes whose intended status is NOT
 * representable by the prefix switch override it.
 *
 * <p>{@link #RESOURCE_RESTORE_EXPIRED} overrides to {@link HttpStatus#GONE}: its code is
 * {@code 410001} but the handler's prefix switch has no {@code 410} branch and would otherwise fall
 * through to {@link HttpStatus#OK}. This mirrors {@code CoreErrorCode.RESOURCE_RESTORE_EXPIRED}.
 */
public enum InfraErrorCode implements ErrorCode, HttpStatusAware {
    /** 400001: Bad request. */
    BAD_REQUEST(400001, "Bad request"),
    /** 400002: Validation failed. */
    VALIDATION_FAILED(400002, "Validation failed"),
    /** 400004: File exceeds the maximum allowed size. */
    FILE_TOO_LARGE(400004, "File exceeds the maximum allowed size"),
    /** 400005: File extension is not allowed. */
    FORBIDDEN_EXTENSION(400005, "File extension is not allowed"),
    /** 400006: File MIME type is not allowed. */
    INVALID_MIME_TYPE(400006, "File MIME type is not allowed"),
    /** 400007: Filename is invalid. */
    FILENAME_INVALID(400007, "Filename is invalid"),
    /** 401001: Unauthorized. */
    UNAUTHORIZED(401001, "Unauthorized"),
    /** 403001: Permission denied. */
    FORBIDDEN(403001, "Permission denied"),
    /** 404004: File not found. */
    FILE_NOT_FOUND(404004, "File not found"),
    /** 404005: Notification not found. */
    NOTIFICATION_NOT_FOUND(404005, "Notification not found"),
    /** 404006: Export job not found. */
    EXPORT_NOT_FOUND(404006, "Export job not found"),
    /** 409002: Export is not ready for download yet. */
    EXPORT_NOT_READY(409002, "Export is not ready for download yet"),
    /** 409003: Storage object is missing; cannot restore. */
    // The underlying S3 object is missing, so the metadata cannot be restored to a downloadable
    // state; the row stays soft-deleted until the object-cleanup job purges it.
    STORAGE_OBJECT_MISSING(409003, "Storage object is missing; cannot restore"),
    /** 500003: Object storage error. */
    STORAGE_ERROR(500003, "Object storage error"),
    /** 503003: Permission service unavailable. */
    PERMISSION_CHECK_FAILED(503003, "Permission service unavailable"),
    /** 410001: Resource restore window has expired. */
    // The 30-day restore window has expired (now >= purge_after). HttpStatusAware -> GONE (410),
    // NOT the 410xxx prefix (the GlobalExceptionHandler switch has no 410 branch).
    RESOURCE_RESTORE_EXPIRED(410001, "Resource restore window has expired") {
        @Override
        public HttpStatus getHttpStatus() {
            return HttpStatus.GONE;
        }
    };

    private final int code;
    private final String message;

    InfraErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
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
        return null;
    }
}
