package com.litetask.infra.application.exportjob;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.dto.exportjob.ExportRequestedEventPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Publishes {@code export.issues.requested} to {@link MqConstants#EXPORT_EXCHANGE}.
 *
 * <p>Publishes synchronously <em>inside</em> the create-export-job transaction (matching
 * {@code FileEventPublisher}'s strict-reliability approach): if RabbitMQ is unreachable the insert
 * rolls back, so no {@code export_jobs} row is left waiting for a request that was never sent. The
 * envelope is round-tripped through JSON→{@code Object} so it is published as a plain map without a
 * {@code __TypeId__} header, matching core-service's outbox wire format and letting the consumer
 * parse it uniformly.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExportJobEventPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    /**
     * Publishes an {@code export.issues.requested} event to {@link MqConstants#EXPORT_EXCHANGE} under
     * the {@code export.issues.requested} routing key. Synchronous and transactional: on serialisation
     * or publish failure it throws so the enclosing job-creation transaction rolls back.
     *
     * @param payload the export request to publish
     * @throws BizException {@link InfraErrorCode#STORAGE_ERROR} if the envelope cannot be serialised
     *         or sent to RabbitMQ
     */
    public void publishExportRequested(ExportRequestedEventPayload payload) {
        EventEnvelope<ExportRequestedEventPayload> envelope = new EventEnvelope<>(
                UUID.randomUUID(), MqConstants.EXPORT_ISSUES_REQUESTED, LocalDateTime.now(), payload);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialise export.issues.requested event", e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to serialise export request event");
        }
        try {
            Object message = objectMapper.readValue(json, Object.class);
            rabbitTemplate.convertAndSend(MqConstants.EXPORT_EXCHANGE, MqConstants.EXPORT_ISSUES_REQUESTED, message);
            log.info("Published export.issues.requested jobId={} projectId={}",
                    payload.exportJobId(), payload.projectId());
        } catch (Exception e) {
            log.error("Failed to publish export.issues.requested — rolling back job creation", e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to publish export request to MQ");
        }
    }
}
