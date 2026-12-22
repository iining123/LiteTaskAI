package com.litetask.core.application.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.core.domain.outbox.LocalOutboxEventEntity;
import com.litetask.core.dto.event.CommentEventPayload;
import com.litetask.core.dto.event.ExportTerminationEvent;
import com.litetask.core.dto.event.IssueEventPayload;
import com.litetask.core.dto.event.ResourceLifecycleEventPayload;
import com.litetask.core.infrastructure.mapper.LocalOutboxEventMapper;
import com.litetask.core.infrastructure.mq.IssueRabbitConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Local-outbox publisher for reliable domain-event delivery (transactional-outbox pattern). A use-case
 * calls {@link #publishEvent} inside its own transaction (the method requires
 * {@code Propagation.MANDATORY}): the serialized {@link EventEnvelope} is persisted to the
 * {@code local_outbox_event} table in the SAME transaction as the business change, then an
 * {@link OutboxSpringEvent} is fired so that RabbitMQ delivery happens after commit via
 * {@link #handleOutboxSpringEvent}.
 *
 * <p>Delivery ({@link #deliverEvent}) sends with publisher confirms, waiting up to
 * {@code publisherConfirmTimeout}, and treats unroutable returns as failures. On failure it bumps
 * {@code retryCount} and schedules the retry with exponential backoff ({@code 10 * retryCount^2}
 * seconds - 10s/40s/90s/160s), marking the event {@code DEAD} after {@value #MAX_RETRY_COUNT}
 * failures. The target exchange is derived from the event-type prefix (see
 * {@link #getExchangeForEventType}). The scheduled {@link OutboxPublisherJob} compensates
 * PENDING/FAILED events that were never delivered (e.g. a crash after commit but before the listener
 * ran, or a failed immediate attempt).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventPublisher {

    private static final int MAX_RETRY_COUNT = 5;

    private final LocalOutboxEventMapper outboxEventMapper;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher springEventPublisher;

    @Value("${litetask.outbox.publisher-confirm-timeout:5s}")
    private Duration publisherConfirmTimeout = Duration.ofSeconds(5);

    /**
     * Persists a new PENDING outbox row for {@code eventType} holding the JSON-serialized
     * {@link EventEnvelope}, then fires {@link OutboxSpringEvent} so the message is sent after the
     * current transaction commits. Must be called inside an open transaction
     * ({@code Propagation.MANDATORY}). Aggregate metadata is extracted from known payload types
     * ({@link IssueEventPayload}, {@link CommentEventPayload}, {@link ExportTerminationEvent},
     * {@link ResourceLifecycleEventPayload}) for routing/dedup; other payloads default to
     * {@code aggregateType="Unknown"} and the event id as the aggregate id.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> void publishEvent(String eventType, T eventPayload) {
        UUID eventId = UUID.randomUUID();
        EventEnvelope<T> envelope = new EventEnvelope<>(
                eventId,
                eventType,
                LocalDateTime.now(),
                eventPayload
        );

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize outbox event payload: {}", eventType, e);
            throw new RuntimeException("Outbox serialization failed", e);
        }

        String exchange = getExchangeForEventType(eventType);
        String routingKey = eventType;

        // Extract aggregate metadata from payload
        String aggregateType = "Unknown";
        UUID aggregateId = null;
        UUID workspaceId = null;
        UUID projectId = null;
        UUID actorId = null;

        if (eventPayload instanceof IssueEventPayload issuePayload) {
            aggregateType = "Issue";
            aggregateId = issuePayload.issueId();
            workspaceId = issuePayload.workspaceId();
            projectId = issuePayload.projectId();
            actorId = issuePayload.actorId();
        } else if (eventPayload instanceof CommentEventPayload commentPayload) {
            aggregateType = "Comment";
            aggregateId = commentPayload.commentId();
            workspaceId = commentPayload.workspaceId();
            projectId = commentPayload.projectId();
            actorId = commentPayload.actorId();
        } else if (eventPayload instanceof ExportTerminationEvent exportPayload) {
            aggregateType = "EXPORT_JOB";
            aggregateId = exportPayload.exportJobId();
            workspaceId = exportPayload.workspaceId();
            projectId = exportPayload.projectId();
            actorId = exportPayload.requesterId();
        } else if (eventPayload instanceof ResourceLifecycleEventPayload lifecyclePayload) {
            // Recoverable-delete lifecycle events (issue.deleted / issue.restored / *.purged ...).
            // Without this branch the payload would silently fall through to aggregateType="Unknown",
            // breaking outbox routing/dedup metadata and any consumer that keys on aggregateType.
            aggregateType = lifecyclePayload.resourceType();
            aggregateId = lifecyclePayload.resourceId();
            workspaceId = lifecyclePayload.workspaceId();
            projectId = lifecyclePayload.projectId();
            actorId = lifecyclePayload.actorId();
        }

        LocalOutboxEventEntity entity = new LocalOutboxEventEntity();
        entity.setId(UUID.randomUUID());
        entity.setEventType(eventType);
        entity.setExchangeName(exchange);
        entity.setRoutingKey(routingKey);
        entity.setAggregateType(aggregateType);
        entity.setAggregateId(aggregateId != null ? aggregateId : eventId);
        entity.setWorkspaceId(workspaceId);
        entity.setProjectId(projectId);
        entity.setActorId(actorId);
        entity.setPayloadJson(payloadJson);
        entity.setStatus("PENDING");
        entity.setRetryCount(0);

        outboxEventMapper.insert(entity);

        // Publish Spring Event to trigger immediate sending after transaction commit
        springEventPublisher.publishEvent(new OutboxSpringEvent(entity.getId()));
    }

    /**
     * {@code AFTER_COMMIT} listener ({@code fallbackExecution = true}, so it also runs when no
     * transaction is active) that triggers immediate delivery of the just-persisted outbox event.
     * Delivery failures are logged and left for {@link OutboxPublisherJob} to retry - the listener
     * never rethrows.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void handleOutboxSpringEvent(OutboxSpringEvent springEvent) {
        log.info("Transaction committed or fallback execution. Attempting immediate delivery for outbox event: {}", springEvent.outboxId());
        try {
            deliverEvent(springEvent.outboxId());
        } catch (Exception e) {
            log.error("Immediate delivery failed for outbox event: {}", springEvent.outboxId(), e);
        }
    }

    /**
     * Sends a single PENDING or FAILED outbox event to RabbitMQ and waits for the publisher confirm
     * (up to {@code publisherConfirmTimeout}), failing on a negative ack or an unroutable return. On
     * success the row is marked PUBLISHED; on failure {@code retryCount} is incremented and the row is
     * marked FAILED with an exponential-backoff {@code nextRetryAt}, or DEAD once
     * {@value #MAX_RETRY_COUNT} retries are exceeded. Events in any other status are left untouched.
     * Shared by the post-commit listener and the scheduled {@link OutboxPublisherJob}.
     */
    public void deliverEvent(UUID outboxId) {
        LocalOutboxEventEntity entity = outboxEventMapper.selectById(outboxId);
        if (entity == null) {
            return;
        }
        String status = entity.getStatus();
        if (!"PENDING".equals(status) && !"FAILED".equals(status)) {
            return;
        }

        try {
            EventEnvelope<?> envelope = objectMapper.readValue(entity.getPayloadJson(), EventEnvelope.class);
            Object envelopeObj = objectMapper.readValue(entity.getPayloadJson(), Object.class);

            // The OutboxPublisherJob runs on a scheduler thread with empty MDC, so the
            // RabbitTemplate's MDC-based header post-processor cannot populate traceId/userId/
            // eventId. Set them explicitly from the persisted envelope + actorId column so the
            // consumer's MDC advice chain restores them (the actorId becomes the userId that
            // ai-service uses to call back into core-service for indexing).
            org.springframework.amqp.core.MessagePostProcessor headerSetter = message -> {
                if (envelope.getEventId() != null) {
                    message.getMessageProperties().setHeader(
                            com.litetask.common.mq.support.MqMdcHelper.HEADER_EVENT_ID,
                            envelope.getEventId().toString());
                }
                if (envelope.getTraceId() != null) {
                    message.getMessageProperties().setHeader(
                            com.litetask.common.mq.support.MqMdcHelper.HEADER_TRACE_ID,
                            envelope.getTraceId());
                }
                if (entity.getActorId() != null) {
                    message.getMessageProperties().setHeader(
                            com.litetask.common.mq.support.MqMdcHelper.HEADER_USER_ID,
                            entity.getActorId().toString());
                }
                return message;
            };
            CorrelationData correlationData = new CorrelationData(entity.getId().toString());
            rabbitTemplate.convertAndSend(
                    entity.getExchangeName(),
                    entity.getRoutingKey(),
                    envelopeObj,
                    headerSetter,
                    correlationData);

            CorrelationData.Confirm confirm;
            try {
                confirm = correlationData.getFuture().get(publisherConfirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for RabbitMQ publisher confirm", e);
            }
            if (!confirm.isAck()) {
                throw new IllegalStateException("RabbitMQ rejected outbox event: " + confirm.getReason());
            }
            ReturnedMessage returned = correlationData.getReturned();
            if (returned != null) {
                throw new IllegalStateException(
                        "RabbitMQ returned unroutable outbox event: replyCode=" + returned.getReplyCode()
                                + ", replyText=" + returned.getReplyText());
            }

            entity.setStatus("PUBLISHED");
            entity.setPublishedAt(LocalDateTime.now());
            entity.setLastError(null);
            outboxEventMapper.updateById(entity);
            log.info("Successfully published outbox event: {}, type: {}", entity.getId(), entity.getEventType());
        } catch (Exception e) {
            log.error("Failed to publish outbox event to RabbitMQ. ID: {}", entity.getId(), e);
            int newRetryCount = entity.getRetryCount() + 1;
            entity.setRetryCount(newRetryCount);

            String errMsg = e.getMessage();
            if (errMsg != null && errMsg.length() > 1000) {
                errMsg = errMsg.substring(0, 1000);
            }
            entity.setLastError(errMsg);

            if (newRetryCount >= MAX_RETRY_COUNT) {
                entity.setStatus("DEAD");
                log.warn("Outbox event marked as DEAD after {} retries. ID: {}", newRetryCount, entity.getId());
            } else {
                entity.setStatus("FAILED");
                // Exponential backoff: 10s, 40s, 90s, 160s ...
                long backoffSeconds = 10L * (long) Math.pow(newRetryCount, 2);
                entity.setNextRetryAt(LocalDateTime.now().plusSeconds(backoffSeconds));
            }
            outboxEventMapper.updateById(entity);
        }
    }

    private String getExchangeForEventType(String eventType) {
        if (eventType.startsWith("notification.")) {
            return IssueRabbitConfig.NOTIFICATION_EXCHANGE;
        } else if (eventType.startsWith("rag.")) {
            return IssueRabbitConfig.RAG_EXCHANGE;
        } else if (eventType.startsWith("export.")) {
            return MqConstants.EXPORT_EXCHANGE;
        } else {
            return IssueRabbitConfig.WORK_EVENT_EXCHANGE;
        }
    }

    /** Spring application event carrying the id of a freshly persisted outbox row (see {@link #publishEvent}). */
    public record OutboxSpringEvent(UUID outboxId) {}
}
