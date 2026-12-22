package com.litetask.common.web.util;

/**
 * Thread-local holder for the current request's trace id.
 * <p>
 * Populated by {@link com.litetask.common.web.filter.TraceIdFilter} at the start of each HTTP
 * request and cleared in its {@code finally} block. Because the value lives in a
 * {@link ThreadLocal}, reads always see the trace id of the thread they run on; asynchronous code
 * must propagate or restore it explicitly, and {@link #clear()} prevents a stale id from leaking
 * into the next request handled by a reused thread.
 */
public class TraceIdContext {
    private static final ThreadLocal<String> TRACE_ID_HOLDER = new ThreadLocal<>();

    public static void setTraceId(String traceId) {
        TRACE_ID_HOLDER.set(traceId);
    }

    public static String getTraceId() {
        return TRACE_ID_HOLDER.get();
    }

    public static void clear() {
        TRACE_ID_HOLDER.remove();
    }
}
