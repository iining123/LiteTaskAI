package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.infra.application.deriveddata.DerivedDataCleanupService;
import com.litetask.infra.application.objectcleanup.ObjectCleanupEnqueueService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes Core's {@code issue.purged} / {@code project.purged} / {@code workspace.purged} lifecycle
 * events from {@link MqConstants#INFRA_OBJECT_PURGE_QUEUE} (bound to {@code work.event.exchange},
 * plan §9.4 / blocking issue #4) and hands them to {@link ObjectCleanupEnqueueService}, which
 * soft-deletes the affected file bindings/assets/documents and enqueues durable S3-cleanup tasks.
 *
 * <p>Reads the raw message body and parses it as {@code EventEnvelope<JsonNode>}, bypassing the
 * {@code __TypeId__} header (the payload is Core's {@code ResourceLifecycleEventPayload}, which
 * infra-service does not share a dependency on). Only {@code resourceId} is needed - for
 * {@code workspace.purged} it is the workspace id, for {@code project.purged} the project id, for
 * {@code issue.purged} the issue id - so the enqueue service can scope its asset lookup.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResourcePurgedConsumer {

    private final ObjectMapper objectMapper;
    private final ObjectCleanupEnqueueService enqueueService;
    private final DerivedDataCleanupService derivedDataCleanupService;

    /**
     * Listener for Core's {@code issue.purged} / {@code project.purged} / {@code workspace.purged}
     * lifecycle events on {@link MqConstants#INFRA_OBJECT_PURGE_QUEUE}. Delegates to
     * {@link ObjectCleanupEnqueueService} for file/object cleanup and {@link DerivedDataCleanupService}
     * for derived-data cleanup. On failure the in-flight transaction (and its consumed-events claim)
     * is rolled back and the failure is re-thrown as {@link AmqpConsumeException} so the retry/DLQ
     * advice chain moves the message aside.
     */
    @RabbitListener(queues = MqConstants.INFRA_OBJECT_PURGE_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());

        UUID eventId = envelope.getEventId();
        String eventType = envelope.getEventType();
        JsonNode payload = envelope.getPayload();
        UUID resourceId = uuid(payload, "resourceId");

        log.info("Received purge event eventId={} type={} resourceId={}", eventId, eventType, resourceId);
        try {
            // File/object cleanup (soft-delete bindings/assets/docs + enqueue S3-cleanup tasks), then
            // derived-data cleanup (notifications + export jobs). Each is its own @Transactional call;
            // both are idempotent, so a retry after a failure re-runs cleanly (the enqueue service's
            // consumed-events claim skips already-done file work; delete/cancel are no-ops on re-run).
            enqueueService.processPurgeEvent(eventId, eventType, resourceId);
            derivedDataCleanupService.cleanupPurged(eventType, resourceId);
        } catch (Exception e) {
            // A failure rolls back the in-flight transaction; the consumed-events claim is undone if the
            // failure was inside it, so a retry re-claims. Surface the failure so the retry / DLQ advice
            // chain can move the message aside after the configured attempts.
            log.error("Failed to process purge event eventId={} type={} resourceId={}", eventId, eventType, resourceId, e);
            throw new AmqpConsumeException("Failed to process purge event " + eventType, e);
        }
    }

    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body, new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse purge message envelope", e);
            throw new AmqpConsumeException("Unparseable purge message envelope", e);
        }
    }

    private static UUID uuid(JsonNode payload, String field) {
        if (payload == null || !payload.has(field) || payload.get(field).isNull()) {
            return null;
        }
        try {
            return UUID.fromString(payload.get(field).asText());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
