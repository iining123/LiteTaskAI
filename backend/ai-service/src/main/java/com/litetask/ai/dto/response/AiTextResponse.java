package com.litetask.ai.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Generic AI text response. Always carries the conversation id and usage metadata
 * but the AI never writes core business tables.
 */
@Schema(name = "AiTextResponse", description = "Generic AI text response with usage metadata")
public record AiTextResponse(
        @Schema(description = "AI conversation id (created on first call, reused afterwards)")
        UUID conversationId,
        @Schema(description = "Assistant text response")
        String content,
        @Schema(description = "Provider tag, e.g. openai / ollama / stub")
        String provider,
        @Schema(description = "Model name reported by ai-service config")
        String model,
        @Schema(description = "Prompt tokens reported by the provider; may be null")
        Integer promptTokens,
        @Schema(description = "Completion tokens reported by the provider; may be null")
        Integer completionTokens,
        @Schema(description = "Total tokens reported by the provider; may be null")
        Integer totalTokens
) {
}
