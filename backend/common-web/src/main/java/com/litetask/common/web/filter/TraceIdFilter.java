package com.litetask.common.web.filter;

import com.litetask.common.web.util.TraceIdContext;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import java.io.IOException;
import java.util.UUID;

/**
 * Servlet filter that establishes the trace id for every HTTP request.
 * <p>
 * Reads the inbound {@code X-Trace-Id} header; if absent or empty, generates a new {@code lt-}
 * prefixed UUID. The trace id is stored in {@link TraceIdContext} and placed in the SLF4J MDC under
 * {@code traceId} so it appears in every log line of the request, and is echoed back in the
 * {@code X-Trace-Id} response header. MDC and {@link TraceIdContext} are both cleared in a
 * {@code finally} block so the id never leaks into another request or thread. Non-HTTP requests are
 * passed through untouched.
 */
public class TraceIdFilter implements Filter {
    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String MDC_TRACE_ID = "traceId";

    /**
     * Resolves or generates the trace id, populates MDC and {@link TraceIdContext}, sets the
     * {@code X-Trace-Id} response header, invokes the filter chain, then removes the trace id from
     * MDC and the context in {@code finally}.
     */
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest httpRequest && response instanceof HttpServletResponse httpResponse) {
            String traceId = httpRequest.getHeader(TRACE_ID_HEADER);
            if (traceId == null || traceId.isEmpty()) {
                traceId = "lt-" + UUID.randomUUID().toString().replace("-", "");
            }

            TraceIdContext.setTraceId(traceId);
            MDC.put(MDC_TRACE_ID, traceId);
            httpResponse.setHeader(TRACE_ID_HEADER, traceId);

            try {
                chain.doFilter(request, response);
            } finally {
                MDC.remove(MDC_TRACE_ID);
                TraceIdContext.clear();
            }
        } else {
            chain.doFilter(request, response);
        }
    }
}
