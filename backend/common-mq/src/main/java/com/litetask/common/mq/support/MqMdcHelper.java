package com.litetask.common.mq.support;

import com.litetask.common.mq.EventEnvelope;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;

import java.util.Map;
import java.util.UUID;

/**
 * Helpers for propagating {@code traceId}/{@code userId}/{@code eventId} through the
 * SLF4J {@link MDC} around a single MQ listener invocation.
 *
 * <p>Values are read from the incoming AMQP message headers (set by the publisher's
 * {@code RabbitTemplate} before-publish post-processor) and/or from an
 * {@link EventEnvelope} method argument, installed for the listener via
 * {@link #captureAndSet}, and the previous context restored via {@link #restore}.
 * Restoring in a {@code finally} block (as {@link com.litetask.common.mq.config.MqMdcAdvice}
 * does) prevents a pooled consumer thread from leaking MDC into the next message it
 * processes.
 */
public class MqMdcHelper {

    private static final String GENERATED_TRACE_PREFIX = "lt-";

    /** AMQP message-header key carrying the correlation {@code traceId}. */
    public static final String HEADER_TRACE_ID = "traceId";
    /** AMQP message-header key carrying the acting {@code userId}. */
    public static final String HEADER_USER_ID = "userId";
    /** AMQP message-header key carrying the {@code eventId}. */
    public static final String HEADER_EVENT_ID = "eventId";

    /**
     * Extracts {@code traceId}/{@code userId}/{@code eventId} for the current listener invocation.
     * Reads them from AMQP message headers first (so a consumer that takes only a {@link Message}
     * still gets them — the publisher sets them from the envelope), then lets an
     * {@link EventEnvelope} method parameter override (envelope wins, matching the original
     * precedence). {@code eventId} in particular is read from the header because producers carry
     * it there; without this a {@code Message}-only listener would never have {@code eventId} in
     * MDC.
     */
    public static String[] extract(Message message, EventEnvelope<?> envelope) {
        String traceId = null;
        String userId = null;
        String eventId = null;
        if (message != null && message.getMessageProperties() != null) {
            traceId = header(message, HEADER_TRACE_ID);
            userId = header(message, HEADER_USER_ID);
            eventId = header(message, HEADER_EVENT_ID);
        }
        if (envelope != null) {
            if (envelope.getTraceId() != null) traceId = envelope.getTraceId();
            if (envelope.getUserId() != null) userId = envelope.getUserId();
            if (envelope.getEventId() != null) eventId = envelope.getEventId().toString();
        }
        return new String[]{traceId, userId, eventId};
    }

    /** Reads the named header from the message, returning its string value, or {@code null} when absent. */
    private static String header(Message message, String name) {
        Object v = message.getMessageProperties().getHeader(name);
        return v == null ? null : v.toString();
    }

    /**
     * Installs the given {@code traceId}/{@code userId}/{@code eventId} into the MDC
     * and returns the previous context map so it can be restored later. Empty values
     * are skipped; when no {@code traceId} is supplied, a fresh one prefixed with
     * {@code lt-} is generated so the listener is still traceable.
     */
    public static Map<String, String> captureAndSet(String traceId, String userId, String eventId) {
        Map<String, String> previous = MDC.getCopyOfContextMap();

        if (traceId != null && !traceId.isEmpty()) {
            MDC.put("traceId", traceId);
        } else {
            MDC.put("traceId", GENERATED_TRACE_PREFIX + UUID.randomUUID().toString().replace("-", ""));
        }

        if (userId != null && !userId.isEmpty()) {
            MDC.put("userId", userId);
        }

        if (eventId != null && !eventId.isEmpty()) {
            MDC.put("eventId", eventId);
        }

        return previous;
    }

    /**
     * Restores the MDC to the state captured by {@link #captureAndSet}. A null or
     * empty previous context clears the whole MDC; otherwise the captured map is
     * restored wholesale. Call in a {@code finally} block so a pooled consumer thread
     * does not leak MDC into the next message.
     */
    public static void restore(Map<String, String> previous) {
        if (previous == null || previous.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(previous);
        }
    }
}
