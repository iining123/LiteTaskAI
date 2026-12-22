package com.litetask.ai.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/** Suggested issues. Caller decides whether to persist them via core-service. */
@Schema(name = "GenerateIssuesResponse",
        description = "AI-suggested issues; ai-service does not persist them, core-service does.")
public record GenerateIssuesResponse(
        /** AI conversation id (created on first call, reused afterwards). */
        UUID conversationId,
        /** Suggested issues for the target project. */
        List<SuggestedIssue> suggestions,
        /** Provider tag, e.g. openai / ollama / stub. */
        String provider,
        /** Model name reported by ai-service config. */
        String model,
        /** Total tokens reported by the provider; may be null. */
        Integer totalTokens
) {
    /** A single AI-suggested issue. Caller decides whether to persist it via core-service. */
    @Schema(name = "SuggestedIssue")
    public record SuggestedIssue(
            /** Suggested issue title. */
            String title,
            /** Suggested issue description. */
            String description,
            /** Suggested priority for the issue. */
            String priority,
            /** Suggested labels for the issue. */
            List<String> labels
    ) {
    }
}
