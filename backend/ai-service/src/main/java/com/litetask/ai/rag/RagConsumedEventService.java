package com.litetask.ai.rag;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.ai.rag.domain.RagConsumedEventEntity;
import com.litetask.ai.rag.infrastructure.RagConsumedEventMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Backs idempotent consumption on the {@code rag.consumed_events} ledger. Mirrors
 * {@code CoreConsumedEventService.claim}: atomically claims {@code (eventId, consumerName)}
 * via {@code ON CONFLICT DO NOTHING} so concurrent / duplicate deliveries are skipped.
 *
 * <p>{@link #release} removes a claim so a FAILED message can be retried by RabbitMQ — without it
 * the idempotency ledger would permanently block a redelivered message whose first attempt failed
 * (the claim was inserted before the indexing ran).
 */
@Service
@RequiredArgsConstructor
public class RagConsumedEventService {

    /** The consumer name this service claims events under on the {@code rag.consumed_events} ledger. */
    public static final String RAG_CONSUMER = "ai-rag";

    private final RagConsumedEventMapper consumedEventMapper;

    /** Returns {@code true} iff this caller was the first to claim {@code (eventId, consumerName)}. */
    public boolean claim(UUID eventId, String consumerName, String eventType) {
        if (eventId == null || consumerName == null) {
            return false;
        }
        RagConsumedEventEntity entity = new RagConsumedEventEntity();
        entity.setEventId(eventId);
        entity.setConsumerName(consumerName);
        entity.setEventType(eventType != null ? eventType : "UNKNOWN");
        entity.setConsumedAt(LocalDateTime.now());
        return consumedEventMapper.insertIgnore(entity) > 0;
    }

    /**
     * Removes the {@code (eventId, consumerName)} claim so a redelivered message (after a failed
     * indexing attempt) is processed again rather than silently skipped. Called only on the
     * failure path of {@link com.litetask.ai.rag.mq.RagIndexConsumer}.
     */
    public void release(UUID eventId, String consumerName) {
        if (eventId == null || consumerName == null) {
            return;
        }
        consumedEventMapper.delete(
                Wrappers.<RagConsumedEventEntity>lambdaQuery()
                        .eq(RagConsumedEventEntity::getEventId, eventId)
                        .eq(RagConsumedEventEntity::getConsumerName, consumerName));
    }
}

