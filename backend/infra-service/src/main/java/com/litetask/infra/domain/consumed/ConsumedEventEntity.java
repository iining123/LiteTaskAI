package com.litetask.infra.domain.consumed;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Idempotent-consumption ledger row. Composite key {@code (eventId, consumerName)} allows the same
 * event to be processed by distinct consumers. Does not extend {@link com.litetask.common.db.BaseEntity}
 * because it carries no surrogate id / audit timestamps — only {@code consumedAt}.
 */
@Data
@EqualsAndHashCode
@ToString
@TableName("consumed_events")
public class ConsumedEventEntity {
    /** Unique identifier of the consumed event (part of the composite key). */
    private UUID eventId;
    /** Name of the consumer that processed the event (part of the composite key). */
    private String consumerName;
    /** Type of the consumed event. */
    private String eventType;
    /** When this consumer consumed the event. */
    private LocalDateTime consumedAt;
}
