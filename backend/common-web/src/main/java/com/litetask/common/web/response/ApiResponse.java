package com.litetask.common.web.response;

import com.litetask.common.core.exception.ErrorCode;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Standard envelope wrapping every API response body, giving all LiteTask services a uniform
 * {@code {code, message, data, traceId}} JSON shape.
 * <p>
 * A {@code code} of 0 means success; non-zero codes are application business codes (see
 * {@link com.litetask.common.core.exception.ErrorCode}). The {@code traceId} ties the response to
 * the originating request's trace id (see {@link TraceIdContext}) for diagnostics. Instances are
 * normally built via the static factory methods and returned from controllers;
 * {@link ApiResponseAdvice} fills in a missing trace id and never double-wraps an existing
 * {@code ApiResponse}.
 */
@Schema(description = "Standard API response envelope")
@Data
public class ApiResponse<T> {
    @Schema(description = "Application response code; 0 means success")
    private int code;
    @Schema(description = "Human-readable response message")
    private String message;
    @Schema(description = "Response payload")
    private T data;
    @Schema(description = "Trace id for request diagnostics")
    private String traceId;

    /**
     * Creates a success envelope wrapping the given payload.
     *
     * @param data the response payload; may be {@code null}
     * @param <T>  the payload type
     * @return an envelope with code 0 and message {@code "success"}
     */
    public static <T> ApiResponse<T> success(T data) {
        ApiResponse<T> response = new ApiResponse<>();
        response.setCode(0);
        response.setMessage("success");
        response.setData(data);
        return response;
    }

    /**
     * Creates a success envelope with a {@code null} payload.
     *
     * @param <T> the payload type
     * @return an envelope with code 0 and message {@code "success"}
     */
    public static <T> ApiResponse<T> success() {
        return success(null);
    }

    /**
     * Creates an error envelope with the given application code and message.
     *
     * @param code    the application error code (non-zero)
     * @param message the human-readable error message
     * @param <T>     the payload type; unused for error responses
     * @return an envelope carrying the given code and message
     */
    public static <T> ApiResponse<T> error(int code, String message) {
        ApiResponse<T> response = new ApiResponse<>();
        response.setCode(code);
        response.setMessage(message);
        return response;
    }

    /**
     * Creates an error envelope from an {@link ErrorCode}'s code and message.
     *
     * @param errorCode the error code to source code and message from
     * @param <T>       the payload type; unused for error responses
     * @return an envelope carrying the error code's code and message
     */
    public static <T> ApiResponse<T> error(ErrorCode errorCode) {
        return error(errorCode.getCode(), errorCode.getMessage());
    }
}
