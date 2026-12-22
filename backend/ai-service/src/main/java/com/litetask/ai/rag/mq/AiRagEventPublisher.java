package com.litetask.ai.rag.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.support.MqMdcHelper;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.common.core.exception.BizException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * Publishes ai-service → infra-service callbacks on {@link RagMqConstants#RAG_EXCHANGE} so that
 * {@code project_documents.status} can transition PENDING → INDEXED / FAILED after a document is
 * (or fails to be) indexed. Best-effort: a publish failure is only logged — the indexing job's own
 * lifecycle is already tracked in {@code rag_index_jobs}, so a missed callback does not corrupt the
 * vector store.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiRagEventPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    public void publishDocumentIndexed(UUID documentId, UUID projectId) {
        publish(RagMqConstants.RAG_DOCUMENT_INDEXED,
                Map.of("documentId", documentId, "projectId", projectId, "status", "INDEXED"));
    }

    public void publishDocumentFailed(UUID documentId, UUID projectId, String errorCode) {
        publish(RagMqConstants.RAG_DOCUMENT_FAILED,
                Map.of("documentId", documentId, "projectId", projectId, "status", "FAILED",
                        "errorCode", errorCode == null ? AiErrorCode.AI_RAG_EMBEDDING_FAILED.name() : errorCode));
    }

    private void publish(String routingKey, Map<String, Object> payload) {
        EventEnvelope<Map<String, Object>> envelope = new EventEnvelope<>(
                UUID.randomUUID(), routingKey, LocalDateTime.now(), payload);
        try {
            String json = objectMapper.writeValueAsString(envelope);
            Object message = objectMapper.readValue(json, Object.class);
            MessagePostProcessor headerSetter = msg -> {
                msg.getMessageProperties().setHeader(MqMdcHelper.HEADER_EVENT_ID, envelope.getEventId().toString());
                String traceId = MDC.get("traceId");
                if (traceId != null) {
                    msg.getMessageProperties().setHeader(MqMdcHelper.HEADER_TRACE_ID, traceId);
                }
                return msg;
            };
            rabbitTemplate.convertAndSend(RagMqConstants.RAG_EXCHANGE, routingKey, message, headerSetter);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize {} callback event", routingKey, e);
        } catch (Exception e) {
            log.warn("Failed to publish {} callback for documentId={}: {}", routingKey,
                    payload.get("documentId"), e.toString());
        }
    }
}
