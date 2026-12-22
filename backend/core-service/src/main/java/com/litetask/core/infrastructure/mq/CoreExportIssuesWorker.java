package com.litetask.core.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.core.application.consumed.CoreConsumedEventService;
import com.litetask.core.application.issue.export.CoreExportIssuesApplicationService;
import com.litetask.core.dto.event.ExportRequestedPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code export.issues.requested} from {@link MqConstants#CORE_EXPORT_QUEUE}.
 *
 * <p>core-service owns the issue rows, so it performs the heavy work: permission check, keyset query,
 * streaming CSV/XLSX generation, and upload to the exports bucket. On any failure it publishes
 * {@code export.issues.failed} (rather than throwing) so the export job lands in a terminal FAILED
 * state the user can see — the only case that rethrows is when recording the failure itself fails
 * (e.g. the DB is down), which lets the retry/DLQ advice chain move the message aside.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CoreExportIssuesWorker {

    private final ObjectMapper objectMapper;
    private final CoreExportIssuesApplicationService exportService;
    private final CoreConsumedEventService consumedEventService;

    /**
     * RabbitMQ listener for {@code export.issues.requested} on
     * {@link MqConstants#CORE_EXPORT_QUEUE}.
     *
     * <p>Parses the envelope and claims the event id for idempotent consumption (a duplicate or
     * redelivered event is skipped), then drives the export through
     * {@link CoreExportIssuesApplicationService}: {@code recordStarted} → {@code processExport} →
     * {@code recordCompleted}. On failure it records the failure (publishing
     * {@code export.issues.failed}) rather than propagating, except when recording the failure
     * itself throws — that is rethrown as {@link AmqpConsumeException} so the retry/DLQ advice chain
     * moves the message aside.
     *
     * @param message the raw RabbitMQ message whose body is an {@link EventEnvelope} JSON
     */
    @RabbitListener(queues = MqConstants.CORE_EXPORT_QUEUE)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());
        UUID eventId = envelope.getEventId();
        String eventType = envelope.getEventType();

        ExportRequestedPayload req;
        try {
            req = objectMapper.treeToValue(envelope.getPayload(), ExportRequestedPayload.class);
        } catch (JsonProcessingException e) {
            // Poison payload — surface the failure so the retry/DLQ policy can move it aside.
            log.error("Unparseable export.issues.requested payload eventId={}", eventId, e);
            throw new AmqpConsumeException("Unparseable export.issues.requested payload for " + eventId, e);
        }

        log.info("Received export.issues.requested eventId={} type={} jobId={} projectId={}",
                eventId, eventType, req.exportJobId(), req.projectId());

        boolean claimed = consumedEventService.claim(eventId, CoreExportMqConfig.EXPORT_CONSUMER, "export.issues.requested");
        if (!claimed) {
            log.info("Skipping duplicate export.issues.requested eventId={} jobId={}", eventId, req.exportJobId());
            return;
        }

        try {
            exportService.recordStarted(req);
            CoreExportIssuesApplicationService.UploadedFile file = exportService.processExport(eventId, req);
            exportService.recordCompleted(req, file);
        } catch (Exception e) {
            log.error("Export generation failed for jobId={}", req.exportJobId(), e);
            try {
                exportService.recordFailed(req, e.getMessage());
            } catch (Exception recordEx) {
                log.error("Failed to publish export.issues.failed for jobId={} — escalating to retry/DLQ",
                        req.exportJobId(), recordEx);
                throw new AmqpConsumeException("Could not record export failure for " + req.exportJobId(), recordEx);
            }
        }
    }

    /**
     * Deserializes the message body into an {@link EventEnvelope}; throws
     * {@link AmqpConsumeException} when the body is not valid envelope JSON so the failure reaches
     * the retry/DLQ advice chain.
     *
     * @param body the raw message bytes
     * @return the parsed event envelope
     */
    private EventEnvelope<JsonNode> parseEnvelope(byte[] body) {
        try {
            return objectMapper.readValue(body,
                    new com.fasterxml.jackson.core.type.TypeReference<EventEnvelope<JsonNode>>() {});
        } catch (IOException e) {
            log.error("Failed to parse export.issues.requested message envelope", e);
            throw new AmqpConsumeException("Unparseable export.issues.requested message envelope", e);
        }
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
