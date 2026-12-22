package com.litetask.core.domain.consumed;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * core-service idempotent-consumption ledger row. Composite key {@code (eventId, consumerName)}
 * lets the same event be processed by distinct consumers. Mirrors infra-service's consumed_events:
 * no surrogate id / audit timestamps, only {@code consumedAt}.
 */
@Data
@EqualsAndHashCode
@ToString
@TableName("consumed_events")
public class CoreConsumedEventEntity {
    /** ID of the MQ event that was consumed (first part of the composite key). */
    private UUID eventId;
    /** Name of the consumer that processed the event (second part of the composite key). */
    private String consumerName;
    /** Type of the consumed event. */
    private String eventType;
    /** Timestamp at which the event was consumed. */
    private LocalDateTime consumedAt;
}
