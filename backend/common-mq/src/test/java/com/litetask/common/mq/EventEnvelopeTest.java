package com.litetask.common.mq;

import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

public class EventEnvelopeTest {

    @Test
    public void testEventEnvelope() {
        EventEnvelope<String> envelope = new EventEnvelope<>();
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        envelope.setEventId(id);
        envelope.setEventType("test.event");
        envelope.setTimestamp(now);
        envelope.setPayload("hello");

        assertEquals(id, envelope.getEventId());
        assertEquals("test.event", envelope.getEventType());
        assertEquals(now, envelope.getTimestamp());
        assertEquals("hello", envelope.getPayload());
    }

    @Test
    public void testEventEnvelopeTraceIdUserId() {
        EventEnvelope<String> envelope = new EventEnvelope<>();
        envelope.setTraceId("trace-abc");
        envelope.setUserId("user-xyz");
        envelope.setEventId(UUID.randomUUID());
        envelope.setEventType("test.event");
        envelope.setTimestamp(LocalDateTime.now());
        envelope.setPayload("data");

        assertEquals("trace-abc", envelope.getTraceId());
        assertEquals("user-xyz", envelope.getUserId());
    }

    @Test
    public void testEventEnvelopeBackwardsCompatibleConstructor() {
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        EventEnvelope<String> envelope = new EventEnvelope<>(id, "test.event", now, "payload");

        assertEquals(id, envelope.getEventId());
        assertEquals("test.event", envelope.getEventType());
        assertEquals(now, envelope.getTimestamp());
        assertEquals("payload", envelope.getPayload());
        assertNull(envelope.getTraceId());
        assertNull(envelope.getUserId());
    }

    @Test
    public void testEventEnvelopeFullConstructor() {
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();
        EventEnvelope<String> envelope = new EventEnvelope<>(id, "test.event", "trace-1", "user-1", now, "payload");

        assertEquals(id, envelope.getEventId());
        assertEquals("test.event", envelope.getEventType());
        assertEquals("trace-1", envelope.getTraceId());
        assertEquals("user-1", envelope.getUserId());
        assertEquals(now, envelope.getTimestamp());
        assertEquals("payload", envelope.getPayload());
    }

    @Test
    public void testDomainEvent() {
        DomainEvent event = new DomainEvent() {
            @Override
            public String getEventType() {
                return "test.domain.event";
            }
        };

        assertNotNull(event.getEventId());
        assertNotNull(event.getOccurredAt());
        assertEquals("test.domain.event", event.getEventType());
    }

    @Test
    public void testIdempotentConsumer() {
        IdempotentConsumer stub = new IdempotentConsumer() {
            private UUID lastEventId;
            
            @Override
            public boolean isProcessed(UUID eventId, String consumerName) {
                return eventId.equals(lastEventId);
            }

            @Override
            public void markProcessed(UUID eventId, String consumerName) {
                lastEventId = eventId;
            }
        };

        UUID eventId = UUID.randomUUID();
        assertFalse(stub.isProcessed(eventId, "test"));
        stub.markProcessed(eventId, "test");
        assertTrue(stub.isProcessed(eventId, "test"));
    }
}
