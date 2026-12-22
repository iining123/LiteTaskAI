package com.litetask.common.web.filter;

import com.litetask.common.core.util.SensitiveDataMasker;
import com.litetask.common.web.config.LoggingProperties;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;

/**
 * Servlet filter that logs an INFO line at the start and end of every HTTP request.
 * <p>
 * Behaviour is driven by {@link LoggingProperties}: it logs method, URI, query string and headers,
 * masking sensitive values when {@link LoggingProperties#isMaskSensitiveFields()} is enabled. When
 * body logging is enabled (see {@link LoggingProperties#isLogRequestBody()} and
 * {@link LoggingProperties#getMaxRequestBodyLogLength()}), request and response bodies are cached
 * via Spring's {@code ContentCachingRequestWrapper}/{@code ContentCachingResponseWrapper}, logged
 * with the response status and duration, then copied back to the response. The end line is written
 * from a {@code finally} block so every request produces one. Non-HTTP requests are passed through
 * untouched.
 */
public class RequestLogFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);
    private final LoggingProperties properties;

    public RequestLogFilter(LoggingProperties properties) {
        this.properties = properties;
    }

    /**
     * Logs the request start line, invokes the filter chain (caching bodies when enabled), and logs
     * the end line with response status and duration from a {@code finally} block.
     */
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
            chain.doFilter(request, response);
            return;
        }

        if (!properties.isRequestLogEnabled()) {
            chain.doFilter(request, response);
            return;
        }

        HttpServletRequest httpRequest = (HttpServletRequest) request;
        HttpServletResponse httpResponse = (HttpServletResponse) response;

        long startTime = System.currentTimeMillis();

        String method = httpRequest.getMethod();
        String uri = httpRequest.getRequestURI();
        String query = httpRequest.getQueryString();

        Map<String, String> headers = properties.isMaskSensitiveFields()
                ? extractAndMaskHeaders(httpRequest)
                : extractHeaders(httpRequest);
        String maskedQuery = properties.isMaskSensitiveFields() ? maskQueryString(query) : query;

        log.info("Request START: method={}, uri={}, query={}, headers={}", method, uri, maskedQuery, headers);

        boolean shouldCacheBody = properties.isLogRequestBody() && properties.getMaxRequestBodyLogLength() > 0;
        ContentCachingRequestWrapper requestWrapper = null;
        ContentCachingResponseWrapper responseWrapper = null;

        if (shouldCacheBody) {
            requestWrapper = new ContentCachingRequestWrapper(httpRequest);
            responseWrapper = new ContentCachingResponseWrapper(httpResponse);
        }

        try {
            if (shouldCacheBody) {
                chain.doFilter(requestWrapper, responseWrapper);
            } else {
                chain.doFilter(request, response);
            }
        } finally {
            long durationMs = System.currentTimeMillis() - startTime;
            int status = shouldCacheBody ? responseWrapper.getStatus() : httpResponse.getStatus();

            if (shouldCacheBody && requestWrapper != null) {
                int maxLen = properties.getMaxRequestBodyLogLength();
                byte[] content = requestWrapper.getContentAsByteArray();
                String bodyPreview = "";
                if (content.length > 0) {
                    bodyPreview = new String(content, requestWrapper.getCharacterEncoding());
                    if (properties.isMaskSensitiveFields()) {
                        bodyPreview = SensitiveDataMasker.maskBody(bodyPreview);
                    }
                    if (bodyPreview.length() > maxLen) {
                        bodyPreview = bodyPreview.substring(0, maxLen) + "...(truncated)";
                    }
                }
                if (!bodyPreview.isEmpty()) {
                    log.info("Request END: method={}, uri={}, status={}, durationMs={}, bodyPreview={}",
                            method, uri, status, durationMs, bodyPreview);
                } else {
                    log.info("Request END: method={}, uri={}, status={}, durationMs={}",
                            method, uri, status, durationMs);
                }
                responseWrapper.copyBodyToResponse();
            } else {
                log.info("Request END: method={}, uri={}, status={}, durationMs={}",
                        method, uri, status, durationMs);
            }
        }
    }

    private Map<String, String> extractAndMaskHeaders(HttpServletRequest request) {
        Map<String, String> headers = new HashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String headerName = headerNames.nextElement();
                String headerValue = request.getHeader(headerName);
                headers.put(headerName, SensitiveDataMasker.mask(headerName, headerValue));
            }
        }
        return headers;
    }

    private Map<String, String> extractHeaders(HttpServletRequest request) {
        Map<String, String> headers = new HashMap<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        if (headerNames != null) {
            while (headerNames.hasMoreElements()) {
                String headerName = headerNames.nextElement();
                String headerValue = request.getHeader(headerName);
                headers.put(headerName, headerValue);
            }
        }
        return headers;
    }

    private String maskQueryString(String query) {
        if (query == null || query.isEmpty()) {
            return query;
        }
        String[] pairs = query.split("&");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            String pair = pairs[i];
            int idx = pair.indexOf("=");
            if (idx > 0) {
                String key = pair.substring(0, idx);
                String value = pair.substring(idx + 1);
                sb.append(key).append("=").append(SensitiveDataMasker.mask(key, value));
            } else {
                sb.append(pair);
            }
            if (i < pairs.length - 1) {
                sb.append("&");
            }
        }
        return sb.toString();
    }
}
