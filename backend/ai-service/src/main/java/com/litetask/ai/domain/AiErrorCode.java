package com.litetask.ai.domain;

import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.web.exception.HttpStatusAware;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * AI-service error codes. Each constant combines a numeric code, an i18n message key and
 * the HTTP status it maps to. Implements both {@link ErrorCode} and {@link HttpStatusAware}
 * so a code can be raised and rendered consistently by the common web layer.
 */
@Getter
@AllArgsConstructor
public enum AiErrorCode implements ErrorCode, HttpStatusAware {

    /** Per-user daily AI quota exhausted. Maps to HTTP 429 Too Many Requests. */
    AI_QUOTA_EXCEEDED(40300, "ai.quota.exceeded", HttpStatus.TOO_MANY_REQUESTS),

    /** Per-user concurrent SSE stream cap exceeded. HTTP 429. */
    AI_SSE_CONCURRENCY_EXCEEDED(40301, "ai.sse.concurrencyExceeded", HttpStatus.TOO_MANY_REQUESTS),

    /** Operation key not supported by ai-service. */
    AI_OPERATION_NOT_SUPPORTED(40400, "ai.operation.notSupported", HttpStatus.BAD_REQUEST),

    /** Empty / blank prompt or missing required input. */
    AI_INPUT_EMPTY(40010, "ai.input.empty", HttpStatus.BAD_REQUEST),

    /** Caller supplied input that exceeds the configured ceiling. */
    AI_INPUT_TOO_LONG(40011, "ai.input.tooLong", HttpStatus.PAYLOAD_TOO_LARGE),

    /** Conversation id not found, or owned by a different user. */
    AI_CONVERSATION_NOT_FOUND(40410, "ai.conversation.notFound", HttpStatus.NOT_FOUND),

    /** Caller has no access to the referenced workspace / project / issue. */
    AI_RESOURCE_FORBIDDEN(40310, "ai.resource.forbidden", HttpStatus.FORBIDDEN),

    /** Upstream LLM provider failed (network error, 5xx, malformed response). HTTP 502. */
    AI_PROVIDER_FAILURE(50300, "ai.provider.failure", HttpStatus.BAD_GATEWAY),

    /** Upstream LLM provider timed out. HTTP 504. */
    AI_PROVIDER_TIMEOUT(50310, "ai.provider.timeout", HttpStatus.GATEWAY_TIMEOUT),

    /** Provider returned but structured-output parsing failed. HTTP 502. */
    AI_OUTPUT_PARSE_FAILURE(50320, "ai.output.parseFailure", HttpStatus.BAD_GATEWAY),

    /** RAG document content type is not supported for extraction. HTTP 415. */
    AI_RAG_UNSUPPORTED_DOCUMENT(41501, "ai.rag.unsupportedDocument", HttpStatus.UNSUPPORTED_MEDIA_TYPE),

    /** RAG document text extraction failed (Tika / read error). HTTP 502. */
    AI_RAG_EXTRACTION_FAILED(50330, "ai.rag.extractionFailed", HttpStatus.BAD_GATEWAY),

    /** RAG embedding call failed upstream. HTTP 502. */
    AI_RAG_EMBEDDING_FAILED(50340, "ai.rag.embeddingFailed", HttpStatus.BAD_GATEWAY);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
