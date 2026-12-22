package com.litetask.core.application.consumed;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.core.domain.consumed.CoreConsumedEventEntity;
import com.litetask.core.infrastructure.mapper.CoreConsumedEventMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Backs idempotent consumption on the {@code core.consumed_events} ledger.
 *
 * <p>{@link #claim(UUID, String, String)} atomically claims {@code (eventId, consumerName)} and
 * returns {@code true} iff this caller was first — concurrent/duplicate deliveries get {@code false}
 * via the composite-PK {@code ON CONFLICT DO NOTHING} insert, with no exception, so it is safe to
 * invoke from within an open transaction.
 */
@Service
@RequiredArgsConstructor
public class CoreConsumedEventService {

    private final CoreConsumedEventMapper consumedEventMapper;

    /**
     * Read-only check of the consumed-events ledger: {@code true} iff an {@code (eventId, consumerName)}
     * record already exists, i.e. this caller has already processed the event. Not atomic - a
     * concurrent duplicate would both observe {@code false}; use {@link #claim} when the check-then-act
     * must be race-free. A null event id or consumer name returns {@code false}.
     */
    public boolean alreadyConsumed(UUID eventId, String consumerName) {
        if (eventId == null || consumerName == null) {
            return false;
        }
        Long count = consumedEventMapper.selectCount(
                Wrappers.<CoreConsumedEventEntity>lambdaQuery()
                        .eq(CoreConsumedEventEntity::getEventId, eventId)
                        .eq(CoreConsumedEventEntity::getConsumerName, consumerName)
        );
        return count != null && count > 0;
    }

    /** Returns {@code true} iff this caller was the first to claim {@code (eventId, consumerName)}. */
    public boolean claim(UUID eventId, String consumerName, String eventType) {
        if (eventId == null || consumerName == null) {
            return false;
        }
        CoreConsumedEventEntity entity = new CoreConsumedEventEntity();
        entity.setEventId(eventId);
        entity.setConsumerName(consumerName);
        entity.setEventType(eventType != null ? eventType : "UNKNOWN");
        entity.setConsumedAt(LocalDateTime.now());
        return consumedEventMapper.insertIgnore(entity) > 0;
    }
}
