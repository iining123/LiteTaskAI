package com.litetask.common.mq;

import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Base type for business events published over RabbitMQ.
 *
 * <p>Concrete subclasses add their domain-specific payload fields and implement
 * {@link #getEventType()} with a stable machine-readable type string. Every event
 * instance is created with a fresh {@link #eventId} and {@link #occurredAt}; an
 * {@link EventEnvelope} carries these values across the wire together with the
 * {@code traceId}/{@code userId} of the triggering request.
 */
@Data
public abstract class DomainEvent {
    /** Unique id for this event occurrence; generated at construction. */
    private UUID eventId = UUID.randomUUID();
    /** Local timestamp of when the event occurred. */
    private LocalDateTime occurredAt = LocalDateTime.now();

    /** Returns the stable machine-readable type string of this event (e.g. {@code email.password.reset}). */
    public abstract String getEventType();
}
