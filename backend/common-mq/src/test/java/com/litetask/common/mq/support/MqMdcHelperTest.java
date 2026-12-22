package com.litetask.common.mq.support;

import com.litetask.common.mq.EventEnvelope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public class MqMdcHelperTest {

    @AfterEach
    void cleanup() {
        MDC.clear();
    }

    @Test
    void extract_readsTraceUserIdEventIdFromHeaders() {
        String eventId = UUID.randomUUID().toString();
        MessageProperties props = new MessageProperties();
        props.setHeader(MqMdcHelper.HEADER_TRACE_ID, "lt-trace");
        props.setHeader(MqMdcHelper.HEADER_USER_ID, "user-1");
        props.setHeader(MqMdcHelper.HEADER_EVENT_ID, eventId);
        Message message = new Message(new byte[0], props);

        String[] mdc = MqMdcHelper.extract(message, null);

        assertEquals("lt-trace", mdc[0]);
        assertEquals("user-1", mdc[1]);
        assertEquals(eventId, mdc[2]);
    }

    @Test
    void extract_envelopeOverridesHeaders() {
        MessageProperties props = new MessageProperties();
        props.setHeader(MqMdcHelper.HEADER_TRACE_ID, "header-trace");
        props.setHeader(MqMdcHelper.HEADER_EVENT_ID, "header-event");
        Message message = new Message(new byte[0], props);
        EventEnvelope<Map<String, Object>> envelope = new EventEnvelope<>(
                UUID.randomUUID(), "rag.issue.index", java.time.LocalDateTime.now(), Map.of());
        envelope.setTraceId("envelope-trace");

        String[] mdc = MqMdcHelper.extract(message, envelope);

        assertEquals("envelope-trace", mdc[0]);
        assertEquals(envelope.getEventId().toString(), mdc[2]);
    }

    @Test
    void extract_returnsNullsWhenNothingPresent() {
        Message message = new Message(new byte[0], new MessageProperties());

        String[] mdc = MqMdcHelper.extract(message, null);

        assertNull(mdc[0]);
        assertNull(mdc[1]);
        assertNull(mdc[2]);
    }

    @Test
    void captureAndSet_shouldSetTraceIdUserIdEventId() {
        Map<String, String> previous = MqMdcHelper.captureAndSet("trace-123", "user-456", "event-789");

        assertEquals("trace-123", MDC.get("traceId"));
        assertEquals("user-456", MDC.get("userId"));
        assertEquals("event-789", MDC.get("eventId"));
        assertTrue(previous == null || previous.isEmpty());
    }

    @Test
    void captureAndSet_shouldGenerateTraceIdWhenNull() {
        MqMdcHelper.captureAndSet(null, "user-1", null);

        String traceId = MDC.get("traceId");
        assertNotNull(traceId);
        assertTrue(traceId.startsWith("lt-"));
        assertEquals("user-1", MDC.get("userId"));
        assertNull(MDC.get("eventId"));
    }

    @Test
    void captureAndSet_shouldGenerateTraceIdWhenEmpty() {
        MqMdcHelper.captureAndSet("", null, null);

        String traceId = MDC.get("traceId");
        assertNotNull(traceId);
        assertTrue(traceId.startsWith("lt-"));
    }

    @Test
    void restore_shouldClearMdcWhenPreviousIsNull() {
        MDC.put("traceId", "existing");
        Map<String, String> previous = MqMdcHelper.captureAndSet("new-trace", "user", "event");

        assertEquals("new-trace", MDC.get("traceId"));

        MqMdcHelper.restore(previous);

        assertEquals("existing", MDC.get("traceId"));
    }

    @Test
    void restore_shouldRestorePreviousContext() {
        MDC.put("traceId", "old-trace");
        MDC.put("userId", "old-user");
        MDC.put("custom", "custom-value");

        Map<String, String> previous = MqMdcHelper.captureAndSet("new-trace", "new-user", "new-event");

        assertEquals("new-trace", MDC.get("traceId"));
        assertEquals("new-user", MDC.get("userId"));
        assertEquals("new-event", MDC.get("eventId"));

        MqMdcHelper.restore(previous);

        assertEquals("old-trace", MDC.get("traceId"));
        assertEquals("old-user", MDC.get("userId"));
        assertEquals("custom-value", MDC.get("custom"));
        assertNull(MDC.get("eventId"));
    }

    @Test
    void restore_shouldClearWhenPreviousIsEmpty() {
        Map<String, String> previous = MqMdcHelper.captureAndSet("trace", "user", "event");

        MqMdcHelper.restore(previous);

        assertNull(MDC.get("traceId"));
        assertNull(MDC.get("userId"));
        assertNull(MDC.get("eventId"));
    }

    @Test
    void fullCycle_shouldNotLeakMdcBetweenMessages() {
        MqMdcHelper.captureAndSet("trace-A", "user-A", "event-A");
        assertEquals("trace-A", MDC.get("traceId"));
        MqMdcHelper.restore(null);

        assertNull(MDC.get("traceId"));
        assertNull(MDC.get("userId"));
        assertNull(MDC.get("eventId"));

        MqMdcHelper.captureAndSet("trace-B", "user-B", "event-B");
        assertEquals("trace-B", MDC.get("traceId"));
        assertEquals("user-B", MDC.get("userId"));
        MqMdcHelper.restore(null);

        assertNull(MDC.get("traceId"));
    }
}
