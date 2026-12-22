package com.litetask.common.core.exception;

/**
 * Contract for machine-readable error codes used by {@link BizException}.
 *
 * <p>An {@code ErrorCode} exposes a stable numeric code for programmatic handling and a
 * human-readable default message. Implementations are {@link CommonErrorCode} (shared across
 * modules) and per-module enums for module-specific failures.
 */
public interface ErrorCode {
    /**
     * Stable numeric code identifying this error.
     *
     * @return the error's numeric code
     */
    int getCode();

    /**
     * Human-readable default message describing the error.
     *
     * @return the default message
     */
    String getMessage();
}
