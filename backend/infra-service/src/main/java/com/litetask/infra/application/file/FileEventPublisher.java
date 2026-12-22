package com.litetask.infra.application.file;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.common.mq.support.MqMdcHelper;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.dto.event.IssueAttachmentEventPayload;
import com.litetask.infra.dto.event.RagDocumentDeletePayload;
import com.litetask.infra.dto.event.RagDocumentEventPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Publishes file-related events to RabbitMQ.
 * <p>
 * The envelope is serialized to JSON inside the calling transaction and deserialized to a generic object on send,
 * matching the wire format produced by core-service's outbox publisher so ai-service consumes all
 * {@code rag.*} events uniformly.
 * <p>
 * <b>Strict Reliability:</b> For MVP, we use synchronous publishing directly inside the business
 * transaction. If RabbitMQ is down, an exception is thrown, causing both the DB insertion and
 * the S3 upload to roll back. This prevents orphaned documents that AI service never learns about.
 * <p>
 * <b>Headers:</b> eventId / userId(actorId) / traceId are copied onto AMQP headers (in addition to
 * living in the envelope) so the common-mq consumer advice chain can restore them into MDC even for
 * {@code Message}-only listeners — the scheduled outbox job in core-service does the same.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FileEventPublisher {

    /** RabbitMQ exchange carrying the RAG document events. */
    public static final String RAG_EXCHANGE = "rag.exchange";
    /** Routing key of the {@code rag.document.index} event. */
    public static final String RAG_DOCUMENT_INDEX = "rag.document.index";
    /** Routing key of the {@code rag.document.delete} event. */
    public static final String RAG_DOCUMENT_DELETE = "rag.document.delete";

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    /**
     * Records a {@code rag.document.index} event for delivery immediately.
     * MUST be invoked from within the file-metadata {@code @Transactional} method.
     */
    public void publishRagDocumentIndex(RagDocumentEventPayload payload) {
        publish(RAG_EXCHANGE, RAG_DOCUMENT_INDEX, payload, payload.actorId());
    }

    /**
     * Records a {@code rag.document.delete} event so ai-service can remove the document's chunks
     * from {@code rag_records}. MUST be invoked from within the {@code @Transactional} delete method.
     */
    public void publishRagDocumentDelete(RagDocumentDeletePayload payload) {
        publish(RAG_EXCHANGE, RAG_DOCUMENT_DELETE, payload, payload.actorId());
    }

    /**
     * Records a {@code file.issue_attachment.created} event so core-service can increment
     * {@code core.issues.attachment_count}. MUST be invoked from within the issue-attachment
     * {@code @Transactional} persist method (same contract as the RAG events: an MQ failure rolls
     * back the DB insertion and, via the caller, the S3 upload).
     */
    public void publishIssueAttachmentCreated(IssueAttachmentEventPayload payload) {
        publish(MqConstants.FILE_EXCHANGE, MqConstants.FILE_ISSUE_ATTACHMENT_CREATED, payload, payload.actorId());
    }

    /**
     * Records a {@code file.issue_attachment.deleted} event so core-service can decrement
     * {@code core.issues.attachment_count}. MUST be invoked from within the {@code @Transactional}
     * {@code deleteFile} method — on MQ failure the soft-delete rolls back so the counter never
     * desynchronizes from the live attachment.
     */
    public void publishIssueAttachmentDeleted(IssueAttachmentEventPayload payload) {
        publish(MqConstants.FILE_EXCHANGE, MqConstants.FILE_ISSUE_ATTACHMENT_DELETED, payload, payload.actorId());
    }

    private <T> void publish(String exchange, String routingKey, T payload, UUID actorId) {
        EventEnvelope<T> envelope = new EventEnvelope<>(
                UUID.randomUUID(), routingKey, LocalDateTime.now(), payload);
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize {} event", routingKey, e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to serialize " + routingKey + " event");
        }

        try {
            Object message = objectMapper.readValue(json, Object.class);
            MessagePostProcessor headerSetter = msg -> {
                msg.getMessageProperties().setHeader(MqMdcHelper.HEADER_EVENT_ID, envelope.getEventId().toString());
                if (actorId != null) {
                    msg.getMessageProperties().setHeader(MqMdcHelper.HEADER_USER_ID, actorId.toString());
                }
                String traceId = MDC.get("traceId");
                if (traceId != null) {
                    msg.getMessageProperties().setHeader(MqMdcHelper.HEADER_TRACE_ID, traceId);
                }
                return msg;
            };
            rabbitTemplate.convertAndSend(exchange, routingKey, message, headerSetter);
            log.info("Published {} event synchronously", routingKey);
        } catch (Exception e) {
            log.error("Failed to publish {} event — rolling back transaction and S3 upload", routingKey, e);
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to publish " + routingKey + " event to MQ");
        }
    }
}
