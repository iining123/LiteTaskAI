package com.litetask.common.core.exception;

/**
 * Shared {@link ErrorCode} values usable by every module.
 *
 * <p>Constants below {@code 1000} use code values that coincide with the HTTP status codes of
 * the same number; {@link #BIZ_ERROR} is the generic fallback for business-rule failures that
 * have no more specific code. Each constant's message is the default surfaced by a
 * {@link BizException} when no custom message is supplied.
 */
public enum CommonErrorCode implements ErrorCode {
    /** Operation succeeded; code {@code 0}, message {@code "success"}. */
    SUCCESS(0, "success"),
    /** Request was malformed or invalid; code {@code 400}. */
    BAD_REQUEST(400, "Bad Request"),
    /** Request lacked valid authentication; code {@code 401}. */
    UNAUTHORIZED(401, "Unauthorized"),
    /** Authenticated caller is not permitted to perform the action; code {@code 403}. */
    FORBIDDEN(403, "Forbidden"),
    /** Requested resource does not exist; code {@code 404}. */
    NOT_FOUND(404, "Not Found"),
    /** Unanticipated failure while handling the request; code {@code 500}. */
    INTERNAL_SERVER_ERROR(500, "Internal Server Error"),
    /** General business-rule violation without a more specific code; code {@code 1000}. */
    BIZ_ERROR(1000, "Business Error");

    private final int code;
    private final String message;

    CommonErrorCode(int code, String message) {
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
}
