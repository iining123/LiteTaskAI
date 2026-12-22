package com.litetask.core.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.core.application.issue.IssueAttachmentCountService;
import com.litetask.core.dto.event.IssueAttachmentEventPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * Consumes {@code file.issue_attachment.created/deleted} from
 * {@link MqConstants#CORE_ISSUE_ATTACHMENT_QUEUE} and delegates to
 * {@link IssueAttachmentCountService} to apply the +/-1 delta to {@code core.issues.attachment_count}.
 *
 * <p>Uses a dedicated listener factory ({@link CoreIssueAttachmentMqConfig#ATTACHMENT_FACTORY}) with
 * retry + DLQ-rejection. Poison (unparseable) envelopes throw so that advice chain moves the message
 * to the DLQ; a null {@code issueId} is logged and dropped (nothing to apply). Idempotency and the
 * atomic claim+delta live in the service's {@code @Transactional apply}, not here.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CoreIssueAttachmentCountWorker {

    private final ObjectMapper objectMapper;
    private final IssueAttachmentCountService countService;

    /**
     * RabbitMQ listener for {@code file.issue_attachment.created/deleted} on
     * {@link MqConstants#CORE_ISSUE_ATTACHMENT_QUEUE}, wired through the dedicated
     * {@link CoreIssueAttachmentMqConfig#ATTACHMENT_FACTORY}.
     *
     * <p>Parses the envelope and delegates to {@link IssueAttachmentCountService#apply} to apply the
     * +/-1 delta to the issue's {@code attachment_count}. A {@code null} {@code issueId} is logged
     * and dropped (nothing to apply); an unparseable envelope or payload is rethrown as
     * {@link AmqpConsumeException} so the factory's retry/DLQ advice chain moves the message to the
     * DLQ. Idempotent consumption (claim + atomic delta) lives in the service's {@code @Transactional}
     * apply, not here.
     *
     * @param message the raw RabbitMQ message whose body is an {@link EventEnvelope} JSON
     */
    @RabbitListener(queues = MqConstants.CORE_ISSUE_ATTACHMENT_QUEUE,
            containerFactory = CoreIssueAttachmentMqConfig.ATTACHMENT_FACTORY)
    public void handle(Message message) {
        EventEnvelope<JsonNode> envelope = parseEnvelope(message.getBody());
        UUID eventId = envelope.getEventId();
        String eventType = envelope.getEventType();

        IssueAttachmentEventPayload payload;
        try {
            payload = objectMapper.treeToValue(envelope.getPayload(), IssueAttachmentEventPayload.class);
        } catch (JsonProcessingException e) {
            log.error("Unparseable {} payload eventId={}", eventType, eventId, e);
            throw new AmqpConsumeException("Unparseable " + eventType + " payload for " + eventId, e);
        }

        if (payload.issueId() == null) {
            log.warn("Attachment-count event {} has null issueId eventId={} — dropping", eventType, eventId);
            return;
        }

        log.info("Received {} eventId={} issueId={}", eventType, eventId, payload.issueId());
        countService.apply(eventId, eventType, payload.issueId());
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
            log.error("Failed to parse attachment-count message envelope", e);
            throw new AmqpConsumeException("Unparseable attachment-count message envelope", e);
        }
    }

    /** Unchecked carrier so listener failures propagate to the retry/DLQ advice chain. */
    public static class AmqpConsumeException extends RuntimeException {
        public AmqpConsumeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
