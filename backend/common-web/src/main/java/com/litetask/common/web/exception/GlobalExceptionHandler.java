package com.litetask.common.web.exception;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.core.exception.CommonErrorCode;
import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.core.util.SensitiveDataMasker;
import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.util.TraceIdContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
/**
 * Global {@link RestControllerAdvice} that converts exceptions thrown by controllers into a unified
 * {@link ApiResponse} envelope carrying a real HTTP status.
 * <p>
 * Mapping strategy:
 * <ul>
 *   <li>{@link BizException} &rarr; an {@link ApiResponse#error(ErrorCode)} envelope; the HTTP
 *       status comes from {@link HttpStatusAware} when the {@link ErrorCode} implements it, else is
 *       derived from the business-code prefix (e.g. {@code 403001} &rarr; 403), else defaults to
 *       {@link HttpStatus#OK} for backwards compatibility (see {@link #resolveHttpStatus});</li>
 *   <li>bean-validation failures ({@link MethodArgumentNotValidException}) and request-binding
 *       failures ({@link ServletRequestBindingException}, {@link MethodArgumentTypeMismatchException},
 *       {@link MissingServletRequestPartException}) &rarr; 400 with a client-safe message;</li>
 *   <li>any other {@link Exception} &rarr; 500 with a generic message.</li>
 * </ul>
 * Every envelope carries the current trace id (see {@link TraceIdContext}) for correlation.
 * Messages and stack traces are sanitized via {@link #sanitize} and {@link #cloneSanitized} before
 * logging and before reaching the response body, so credentials and other secrets are never leaked.
 */
public class GlobalExceptionHandler {

    /**
     * Maps {@link BizException} to a JSON envelope and a real HTTP status.
     * <p>
     * Resolution order:
     * <ol>
     *   <li>If the {@link ErrorCode} implements {@link HttpStatusAware}, use its declared status.</li>
     *   <li>Otherwise, derive status from the business-code HTTP prefix when present
     *       (e.g. {@code 403001} → 403, {@code 409001} → 409), or use the simple common
     *       code directly (e.g. {@code 400} → 400).</li>
     *   <li>Otherwise fall back to {@link HttpStatus#OK} for backwards compatibility.</li>
     * </ol>
     * This is required for ai-service to surface 429 / 502 / 504 at the HTTP layer
     * (gateway rate limiting, retries, upstream-failure dashboards) instead of
     * burying them in a 200 with a JSON {@code code} field.
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<?>> handleBizException(BizException e) {
        // BizException.getMessage() is a developer-facing message key (e.g. "auth.invalid.credentials"),
        // not raw user input, so it is safe to log. But we still sanitize defensively.
        log.warn("Business exception code={} message={}", e.getErrorCode().getCode(), sanitize(e.getMessage()));
        ApiResponse<?> response = ApiResponse.error(e.getErrorCode());
        response.setTraceId(TraceIdContext.getTraceId());
        return ResponseEntity.status(resolveHttpStatus(e.getErrorCode())).body(response);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<?>> handleValidationException(MethodArgumentNotValidException e) {
        // NEVER log e.getMessage() — it contains the raw rejected values including passwords.
        // Log only field-name + constraint-message; the rejected value is never in the log.
        String fields = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ":" + error.getDefaultMessage())
                .collect(Collectors.joining(", "));
        log.warn("Validation failed for fields: [{}]", fields);
        String errorMsg = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("Validation failed");
        ApiResponse<?> response = ApiResponse.error(CommonErrorCode.BAD_REQUEST.getCode(), errorMsg);
        response.setTraceId(TraceIdContext.getTraceId());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * Maps request-binding failures (missing required request parameter or multipart part, missing
     * path variable, missing request header, wrong-type path/query value) to <b>400</b> instead of
     * letting them fall through to {@link #handleException} and surface as 500.
     * <p>
     * The previous handler set let {@link MissingServletRequestParameterException} reach the
     * generic {@code Exception} handler, so a client omitting {@code workspaceId} from a multipart
     * upload received {@code 500 Internal Server Error} — which reads as "the server is broken"
     * to API consumers and dashboards, when in fact the client request was malformed.
     * <p>
     * Subclasses of {@link ServletRequestBindingException} cover missing parameters, headers, path
     * variables, and matrix variables. {@link MissingServletRequestPartException} is a separate
     * Spring multipart exception, so it is listed explicitly. The message is taken from the
     * framework exception (always developer-targeted, no user data) and run through
     * {@link #sanitize} before being put in the response body and log.
     */
    @ExceptionHandler({
            ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestPartException.class
    })
    public ResponseEntity<ApiResponse<?>> handleRequestBindingException(Exception e) {
        String safeMessage = sanitize(e.getMessage());
        log.warn("Bad request: {} ({})", e.getClass().getSimpleName(), safeMessage);
        ApiResponse<?> response = ApiResponse.error(CommonErrorCode.BAD_REQUEST.getCode(), safeMessage);
        response.setTraceId(TraceIdContext.getTraceId());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * Maps an upload over {@code spring.servlet.multipart.max-file-size} / {@code max-request-size}
     * to <b>413</b>. Without this the generic handler below reported it as a 500.
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<?>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException e) {
        log.warn("Upload rejected: exceeds the configured multipart size limit");
        ApiResponse<?> response = ApiResponse.error(HttpStatus.PAYLOAD_TOO_LARGE.value(),
                "File exceeds the maximum allowed size");
        response.setTraceId(TraceIdContext.getTraceId());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(response);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<?>> handleException(Exception e) {
        // Exception message may contain credentials (provider errors echo Authorization
        // headers, API keys, or full prompts). Passing the raw exception object to the log
        // framework would print `Throwable.toString()` which is `Class: rawMessage`, leaking
        // the unsanitized message before the stack trace. Build a sanitized clone that
        // preserves the original stack trace (file/line — credential-free) but with a
        // scrubbed message, then log THAT instead of the raw exception.
        log.error("Unhandled exception class={} message={}",
                e.getClass().getName(), sanitize(e.getMessage()), cloneSanitized(e));
        ApiResponse<?> response = ApiResponse.error(CommonErrorCode.INTERNAL_SERVER_ERROR);
        response.setTraceId(TraceIdContext.getTraceId());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    /**
     * Builds a sanitized clone of an exception chain: the message is run through
     * {@link #sanitize}, but the stack frames are copied as-is (they contain only class /
     * method / file / line numbers — no credentials). The cause chain is sanitized
     * recursively so a leaky message buried deep in the chain still gets scrubbed.
     */
    private static Throwable cloneSanitized(Throwable original) {
        if (original == null) return null;
        Throwable causeClone = cloneSanitized(original.getCause());
        // Use Throwable directly so the synthetic class name doesn't suggest a real type.
        Throwable clone = new Throwable("[" + original.getClass().getName() + "] "
                + sanitize(original.getMessage()), causeClone);
        clone.setStackTrace(original.getStackTrace());
        return clone;
    }

    /**
     * Strips known credential patterns from exception messages before logging.
     * Uses the same defensive logic as {@link SensitiveDataMasker}.
     */
    private static String sanitize(String message) {
        if (message == null) return null;
        // Apply the same second-pass scrub the masker does for free-form bodies.
        return SensitiveDataMasker.maskBody(message);
    }

    private static HttpStatus resolveHttpStatus(ErrorCode errorCode) {
        if (errorCode instanceof HttpStatusAware aware && aware.getHttpStatus() != null) {
            return aware.getHttpStatus();
        }
        // Fall back to prefix-based mapping for services that encode the intended
        // HTTP status in business codes (e.g. 403001 -> 403, 409001 -> 409).
        int code = errorCode.getCode();
        int httpCode = code >= 1000 ? code / 1000 : code;
        return switch (httpCode) {
            case 400 -> HttpStatus.BAD_REQUEST;
            case 401 -> HttpStatus.UNAUTHORIZED;
            case 403 -> HttpStatus.FORBIDDEN;
            case 404 -> HttpStatus.NOT_FOUND;
            case 409 -> HttpStatus.CONFLICT;
            case 500 -> HttpStatus.INTERNAL_SERVER_ERROR;
            case 503 -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.OK;
        };
    }
}
