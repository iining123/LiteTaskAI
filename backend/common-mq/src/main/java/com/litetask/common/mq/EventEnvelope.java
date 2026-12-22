package com.litetask.common.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Wire format for events published over RabbitMQ.
 *
 * <p>Combines the event identity and tracing metadata with the typed payload, so a
 * consumer can log and correlate an event via {@code traceId}/{@code userId} without
 * knowing the payload class. The {@code eventId} doubles as the deduplication key:
 * together with the consumer name it is what {@link IdempotentConsumer} records as
 * "already processed", protecting against at-least-once re-deliveries.
 *
 * <p>The {@code @NoArgsConstructor}/{@code @AllArgsConstructor} pair supports JSON
 * (de)serialization by the shared {@code Jackson2JsonMessageConverter}.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class EventEnvelope<T> {
    /** Unique id of the event occurrence; also the dedup-key component for {@link IdempotentConsumer}. */
    private UUID eventId;
    /** Machine-readable event type string (see {@link DomainEvent#getEventType()}). */
    private String eventType;
    /** Correlation id used for tracing across service boundaries. */
    private String traceId;
    /** Id of the user whose action produced the event, if any. */
    private String userId;
    /** When the event occurred. */
    private LocalDateTime timestamp;
    /** The domain-specific event payload. */
    private T payload;

    /**
     * Convenience constructor for producers that have not yet resolved a
     * {@code traceId}/{@code userId}; both are left {@code null}.
     */
    public EventEnvelope(UUID eventId, String eventType, LocalDateTime timestamp, T payload) {
        this.eventId = eventId;
        this.eventType = eventType;
        this.timestamp = timestamp;
        this.payload = payload;
    }
}
