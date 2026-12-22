package com.litetask.infra.application.consumed;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.common.mq.IdempotentConsumer;
import com.litetask.infra.domain.consumed.ConsumedEventEntity;
import com.litetask.infra.infrastructure.mapper.ConsumedEventMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Backs the {@link IdempotentConsumer} contract on the {@code infra.consumed_events} ledger and
 * exposes a richer {@link #markConsumed(UUID, String, String)} that also captures {@code eventType}.
 */
@Service
@RequiredArgsConstructor
public class ConsumedEventService implements IdempotentConsumer {

    private final ConsumedEventMapper consumedEventMapper;

    /**
     * Returns {@code true} iff the {@code (eventId, consumerName)} pair is already recorded in the
     * consumed ledger. A null {@code eventId} or {@code consumerName} is treated as not consumed.
     *
     * @param eventId the event id to look up
     * @param consumerName the consumer that would have processed it
     * @return {@code true} if the pair is already recorded, {@code false} otherwise
     */
    public boolean alreadyConsumed(UUID eventId, String consumerName) {
        if (eventId == null || consumerName == null) {
            return false;
        }
        Long count = consumedEventMapper.selectCount(
                Wrappers.<ConsumedEventEntity>lambdaQuery()
                        .eq(ConsumedEventEntity::getEventId, eventId)
                        .eq(ConsumedEventEntity::getConsumerName, consumerName)
        );
        return count != null && count > 0;
    }

    /**
     * Atomically claims {@code (eventId, consumerName)} and returns {@code true} iff this caller
     * was the first to do so. Concurrent callers for the same key get {@code false} via the
     * composite-PK {@code ON CONFLICT DO NOTHING} insert — no exception, so it is safe to invoke
     * from within an open transaction.
     */
    public boolean claim(UUID eventId, String consumerName, String eventType) {
        if (eventId == null || consumerName == null) {
            return false;
        }
        ConsumedEventEntity entity = new ConsumedEventEntity();
        entity.setEventId(eventId);
        entity.setConsumerName(consumerName);
        entity.setEventType(eventType != null ? eventType : "UNKNOWN");
        entity.setConsumedAt(LocalDateTime.now());
        return consumedEventMapper.insertIgnore(entity) > 0;
    }

    /**
     * Records that {@code consumerName} consumed {@code eventId}, capturing {@code eventType}.
     * Delegates to {@link #claim}, so the insert is atomic and a concurrent duplicate claim for the
     * same pair is a no-op (returns {@code false}).
     */
    public void markConsumed(UUID eventId, String consumerName, String eventType) {
        claim(eventId, consumerName, eventType);
    }

    /** {@inheritDoc} — implemented as {@link #alreadyConsumed}. */
    @Override
    public boolean isProcessed(UUID eventId, String consumerName) {
        return alreadyConsumed(eventId, consumerName);
    }

    /**
     * {@inheritDoc} — delegates to {@link #markConsumed} with {@code eventType} "UNKNOWN", as the
     * interface contract carries no event type.
     */
    @Override
    public void markProcessed(UUID eventId, String consumerName) {
        markConsumed(eventId, consumerName, "UNKNOWN");
    }
}
