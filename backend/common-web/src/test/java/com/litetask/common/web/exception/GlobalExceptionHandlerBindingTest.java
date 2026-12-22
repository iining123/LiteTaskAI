package com.litetask.common.web.exception;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.core.exception.CommonErrorCode;
import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.web.response.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression guard for the bind-error -&gt; HTTP 400 mapping.
 * <p>
 * Before this handler existed, omitting a required {@code @RequestParam} produced
 * {@link MissingServletRequestParameterException}, which fell through to the generic
 * {@code Exception} handler and surfaced as <b>500 Internal Server Error</b> with body
 * {@code {"code":500,"message":"Internal Server Error"}} — which reads to API consumers and
 * dashboards as a server-side fault rather than the client-side validation error it is.
 */
class GlobalExceptionHandlerBindingTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void missingRequestParameterMapsTo400() {
        MissingServletRequestParameterException e =
                new MissingServletRequestParameterException("workspaceId", "UUID");

        ResponseEntity<ApiResponse<?>> resp = handler.handleRequestBindingException(e);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ApiResponse<?> body = bodyOf(resp);
        assertThat(body.getCode()).isEqualTo(400);
        // The Spring-generated message has the form "Required request parameter 'workspaceId' ..."
        // — we don't assert the whole thing because that would couple us to Spring's wording,
        // but it must at least surface which parameter was missing.
        assertThat(body.getMessage()).contains("workspaceId");
    }

    @Test
    void uploadOverMultipartLimitMapsTo413() {
        // Spring throws this when a part exceeds spring.servlet.multipart.max-file-size; it used
        // to reach the generic handler and surface as 500.
        ResponseEntity<ApiResponse<?>> resp = handler.handleMaxUploadSizeExceeded(
                new org.springframework.web.multipart.MaxUploadSizeExceededException(1024));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(bodyOf(resp).getCode()).isEqualTo(413);
        assertThat(bodyOf(resp).getMessage()).contains("maximum allowed size");
    }

    @Test
    void missingRequestHeaderMapsTo400() {
        // MissingRequestHeaderException extends ServletRequestBindingException — confirms the
        // parent-type handler also covers missing header / matrix variable / path variable.
        MissingRequestHeaderException e =
                new MissingRequestHeaderException("X-User-Id", forParameter());

        ResponseEntity<ApiResponse<?>> resp = handler.handleRequestBindingException(e);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bodyOf(resp).getCode()).isEqualTo(400);
    }

    @Test
    void missingMultipartPartMapsTo400() {
        MissingServletRequestPartException e = new MissingServletRequestPartException("file");

        ResponseEntity<ApiResponse<?>> resp = handler.handleRequestBindingException(e);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ApiResponse<?> body = bodyOf(resp);
        assertThat(body.getCode()).isEqualTo(400);
        assertThat(body.getMessage()).contains("file");
    }

    @Test
    void bizExceptionUsesHttpStatusAwareStatus() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(StatusAwareErrorCode.CONFLICT_BY_STATUS));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        ApiResponse<?> body = bodyOf(resp);
        assertThat(body.getCode()).isEqualTo(123456);
        assertThat(body.getMessage()).isEqualTo("status aware conflict");
    }

    @Test
    void bizExceptionWithSimpleCode400ReturnsBadRequest() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(CommonErrorCode.BAD_REQUEST));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(bodyOf(resp).getCode()).isEqualTo(CommonErrorCode.BAD_REQUEST.getCode());
    }

    @Test
    void bizExceptionWithMultiDigit403ReturnsForbidden() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(PrefixErrorCode.FORBIDDEN));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(bodyOf(resp).getCode()).isEqualTo(PrefixErrorCode.FORBIDDEN.getCode());
    }

    @Test
    void bizExceptionWithMultiDigit404ReturnsNotFound() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(PrefixErrorCode.NOT_FOUND));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(bodyOf(resp).getCode()).isEqualTo(PrefixErrorCode.NOT_FOUND.getCode());
    }

    @Test
    void bizExceptionWithMultiDigit409ReturnsConflict() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(PrefixErrorCode.CONFLICT));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(bodyOf(resp).getCode()).isEqualTo(PrefixErrorCode.CONFLICT.getCode());
    }

    @Test
    void bizExceptionWithMultiDigit500ReturnsInternalServerError() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(PrefixErrorCode.INTERNAL_ERROR));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(bodyOf(resp).getCode()).isEqualTo(PrefixErrorCode.INTERNAL_ERROR.getCode());
    }

    @Test
    void bizExceptionWithMultiDigit503ReturnsServiceUnavailable() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(PrefixErrorCode.SERVICE_UNAVAILABLE));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(bodyOf(resp).getCode()).isEqualTo(PrefixErrorCode.SERVICE_UNAVAILABLE.getCode());
    }

    @Test
    void bizExceptionWithUnmappedPrefixFallsBackToOk() {
        ResponseEntity<ApiResponse<?>> resp = handler.handleBizException(
                new BizException(CommonErrorCode.BIZ_ERROR));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(bodyOf(resp).getCode()).isEqualTo(CommonErrorCode.BIZ_ERROR.getCode());
    }

    private static ApiResponse<?> bodyOf(ResponseEntity<ApiResponse<?>> response) {
        return Objects.requireNonNull(response.getBody());
    }

    private enum PrefixErrorCode implements ErrorCode {
        FORBIDDEN(403001, "Permission denied"),
        NOT_FOUND(404001, "Not found"),
        CONFLICT(409001, "Conflict"),
        INTERNAL_ERROR(500003, "Object storage error"),
        SERVICE_UNAVAILABLE(503003, "Permission service unavailable");

        private final int code;
        private final String message;

        PrefixErrorCode(int code, String message) {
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

    private enum StatusAwareErrorCode implements ErrorCode, HttpStatusAware {
        CONFLICT_BY_STATUS(123456, "status aware conflict", HttpStatus.CONFLICT);

        private final int code;
        private final String message;
        private final HttpStatus httpStatus;

        StatusAwareErrorCode(int code, String message, HttpStatus httpStatus) {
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

    /** Helper: produces a MethodParameter pointing at this method itself (the param index is
     *  irrelevant — Spring's constructor just stores it). */
    private static org.springframework.core.MethodParameter forParameter() {
        try {
            return new org.springframework.core.MethodParameter(
                    GlobalExceptionHandlerBindingTest.class.getDeclaredMethod("forParameter"), -1);
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
