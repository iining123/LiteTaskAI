package com.litetask.common.web.response;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.web.util.TraceIdContext;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * {@link ResponseBodyAdvice} that wraps controller return values in an {@link ApiResponse}
 * envelope and fills in the {@code traceId} from {@link TraceIdContext} when missing.
 * <p>
 * Bodies are returned unchanged (not wrapped) for:
 * <ul>
 *   <li>actuator, OpenAPI docs and Swagger UI endpoints;</li>
 *   <li>streamed binary payloads ({@link org.springframework.core.io.Resource}) — wrapping them
 *       would corrupt the download;</li>
 *   <li>bodies that are already an {@link ApiResponse} — only a missing trace id is filled in.</li>
 * </ul>
 * {@code String} returns are rewritten to a JSON-serialised envelope with the content type forced
 * to {@code application/json}. Because this advice runs while the response body is being written,
 * it also sees envelopes produced by {@link GlobalExceptionHandler}; the {@code instanceof
 * ApiResponse} check prevents those from being double-wrapped.
 */
@RestControllerAdvice
public class ApiResponseAdvice implements ResponseBodyAdvice<Object> {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    /**
     * Wraps the body in an {@link ApiResponse} unless it should be skipped (see class doc), fills in
     * the trace id, and serialises {@code String} bodies as JSON.
     */
    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class<? extends HttpMessageConverter<?>> selectedConverterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        // Exclude actuator health, prometheus, and documentation endpoints from wrapping
        String path = request.getURI().getPath();
        if (path != null && (path.startsWith("/actuator") || path.contains("/v3/api-docs") || path.contains("/swagger-ui"))) {
            return body;
        }

        // Do not wrap streamed binary payloads (e.g. file downloads returned as InputStreamResource /
        // ByteArrayResource) — wrapping those in ApiResponse would corrupt the binary payload.
        if (body instanceof org.springframework.core.io.Resource) {
            return body;
        }

        if (body instanceof ApiResponse<?> apiResponse) {
            if (apiResponse.getTraceId() == null || apiResponse.getTraceId().isEmpty()) {
                apiResponse.setTraceId(TraceIdContext.getTraceId());
            }
            return apiResponse;
        }

        ApiResponse<Object> wrappedResponse = ApiResponse.success(body);
        wrappedResponse.setTraceId(TraceIdContext.getTraceId());

        if (body instanceof String) {
            try {
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                return objectMapper.writeValueAsString(wrappedResponse);
            } catch (Exception e) {
                throw new RuntimeException("Failed to serialize ApiResponse for String return type", e);
            }
        }

        return wrappedResponse;
    }
}
