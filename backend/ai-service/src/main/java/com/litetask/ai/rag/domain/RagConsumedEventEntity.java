package com.litetask.ai.rag.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * ai-service RAG idempotent-consumption ledger row. Composite key {@code (eventId, consumerName)}.
 * Mirrors {@code core.consumed_events} / {@code infra.consumed_events}.
 */
@Data
@EqualsAndHashCode
@ToString
@TableName("rag.consumed_events")
public class RagConsumedEventEntity {
    /** Business event id; half of the composite key {@code (eventId, consumerName)}. */
    private UUID eventId;
    /** Consumer that claimed the event; half of the composite key {@code (eventId, consumerName)}. */
    private String consumerName;
    /** Type of the consumed event (e.g. {@code rag.issue.index}). */
    private String eventType;
    /** Timestamp when the consumer claimed (consumed) the event. */
    private LocalDateTime consumedAt;
}
