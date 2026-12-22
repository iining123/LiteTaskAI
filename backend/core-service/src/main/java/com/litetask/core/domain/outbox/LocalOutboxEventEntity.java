package com.litetask.core.domain.outbox;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Local transactional-outbox row. Maps the {@code local_outbox_events} table: a domain event is
 * persisted here inside the producing transaction so it can be published to the message bus
 * reliably after commit and retried (until {@code PUBLISHED} or {@code DEAD}) by
 * {@link com.litetask.core.application.outbox.OutboxEventPublisher} and
 * {@link com.litetask.core.application.outbox.OutboxPublisherJob}.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("local_outbox_events")
public class LocalOutboxEventEntity extends BaseEntity {
    /** Type of the domain event to publish (also used as the routing key). */
    private String eventType;
    /** RabbitMQ exchange the event is published to. */
    private String exchangeName;
    /** Routing key used when publishing the event (equals the event type). */
    private String routingKey;
    /** Type of the aggregate the event originates from (e.g. Issue, Comment); used for routing/dedup. */
    private String aggregateType;
    /** ID of the aggregate the event originates from. */
    private UUID aggregateId;
    /** Workspace the event belongs to, when applicable. */
    private UUID workspaceId;
    /** Project the event belongs to, when applicable. */
    private UUID projectId;
    /** ID of the user who triggered the event. */
    private UUID actorId;
    /** JSON-serialized {@link com.litetask.common.mq.EventEnvelope} carrying the event payload. */
    private String payloadJson;
    private String status; // PENDING, PUBLISHED, FAILED, DEAD
    /** Number of publish attempts made so far. */
    private Integer retryCount;
    /** Earliest time at which the next publish retry may run. */
    private LocalDateTime nextRetryAt;
    /** Timestamp of the last successful publish. */
    private LocalDateTime publishedAt;
    /** Message of the last publish failure; cleared once the event is published. */
    private String lastError;
}
