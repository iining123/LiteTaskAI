package com.litetask.common.mq;

import java.util.UUID;

/**
 * Contract for duplicate-delivery protection of consumed events.
 *
 * <p>RabbitMQ delivery is at-least-once, so the same event can arrive more than once
 * (e.g. after a consumer crash or connection recovery). Implementations record which
 * {@code (eventId, consumerName)} pairs have already been handled; listeners call
 * {@link #isProcessed} before applying an event and {@link #markProcessed} only after
 * it has been processed successfully, so a re-delivered event is skipped rather than
 * applied twice. The {@code consumerName} scopes the record, letting different
 * consumers handle the same event independently.
 */
public interface IdempotentConsumer {
    /** Returns whether {@code eventId} has already been processed by {@code consumerName}. */
    boolean isProcessed(UUID eventId, String consumerName);

    /** Records that {@code consumerName} has successfully processed {@code eventId}. */
    void markProcessed(UUID eventId, String consumerName);
}
