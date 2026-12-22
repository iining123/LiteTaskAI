package com.litetask.ai.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Typed payloads for the {@code POST /api/v1/ai/assist/stream} SSE event sequence.
 * <p>
 * These records are not deserialized at runtime - the controller writes plain JSON via
 * {@link com.fasterxml.jackson.databind.ObjectMapper}. They exist so the OpenAPI document
 * can reference each event payload by name instead of asking clients to read a multi-line
 * Swagger example. Each event payload is published as its own component schema.
 * <p>
 * Event order on a successful stream: {@link Metadata} → {@link Delta} (repeated)
 * → {@link Done}. On upstream failure: {@link Metadata} → {@link Error} (no {@code Done}).
 */
public final class SseEventSchemas {

    private SseEventSchemas() {
    }

    /** First event of every stream. Sent before any delta. */
    @Schema(name = "SseMetadataPayload",
            description = "Payload of the `metadata` SSE event - sent once at stream start.")
    public record Metadata(
            @Schema(description = "AI conversation id (created on first call, reused afterwards).")
            UUID conversationId,
            @Schema(description = "Provider tag, e.g. openai / ollama / stub.")
            String provider,
            @Schema(description = "Model name reported by ai-service config.")
            String model,
            @Schema(description = "Hard server-side timeout in seconds. After this the server "
                    + "sends an `error` event and closes the stream.")
            long timeoutSeconds
    ) {
    }

    /** One per chunk of generated text from the model. May fire many times. */
    @Schema(name = "SseDeltaPayload",
            description = "Payload of a `delta` SSE event - one per generated chunk.")
    public record Delta(
            @Schema(description = "Incremental text chunk. Concatenate all delta texts in order "
                    + "to obtain the full assistant response.")
            String text
    ) {
    }

    /** Sent once on successful completion. Mutually exclusive with {@link Error}. */
    @Schema(name = "SseDonePayload",
            description = "Payload of the `done` SSE event - sent once on success.")
    public record Done(
            @Schema(description = "Provider-reported finish reason, e.g. `stop`.")
            String finishReason,
            @Schema(description = "Total characters in the accumulated assistant text.")
            int totalChars,
            @Schema(description = "Number of `delta` events sent during this stream.")
            int deltaCount,
            @Schema(description = "Provider-reported total tokens. Null when the provider did "
                    + "not include a usage block in any chunk.")
            Integer totalTokens
    ) {
    }

    /** Sent on upstream failure or persistence failure. Mutually exclusive with {@link Done}. */
    @Schema(name = "SseErrorPayload",
            description = "Payload of the `error` SSE event - sent on upstream failure, "
                    + "persistence failure, or client timeout.")
    public record Error(
            @Schema(description = "Server-side error code, e.g. `AI_PROVIDER_FAILURE`, "
                    + "`AI_PROVIDER_TIMEOUT`.")
            String errorCode,
            @Schema(description = "Short, sanitized error message safe for display.")
            String message
    ) {
    }
}
