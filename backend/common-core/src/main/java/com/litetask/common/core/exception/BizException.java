package com.litetask.common.core.exception;

/**
 * Unchecked business exception carrying a structured {@link ErrorCode}.
 *
 * <p>Thrown from service layers so a single global handler can translate it into a uniform
 * error response instead of each caller inventing its own message. The {@link ErrorCode} is
 * always retained (see {@link #getErrorCode()}), so callers can classify the failure even when
 * a custom message overrides the code's default text.
 */
public class BizException extends RuntimeException {
    private final ErrorCode errorCode;

    public BizException(ErrorCode errorCode) {
        super(errorCode.getMessage());
        this.errorCode = errorCode;
    }

    /**
     * Creates an exception classified by {@code errorCode} but carrying {@code customMessage}
     * in place of the code's default message. The error code is still preserved for
     * programmatic classification.
     *
     * @param errorCode     the error code classifying this failure
     * @param customMessage the message to surface to the caller
     */
    public BizException(ErrorCode errorCode, String customMessage) {
        super(customMessage);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }
}
