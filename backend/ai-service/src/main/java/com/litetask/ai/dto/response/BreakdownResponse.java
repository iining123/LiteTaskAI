package com.litetask.ai.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * Response body for the AI sub-issue breakdown operation. Carries the suggested
 * sub-issues for a parent issue; ai-service does not persist them.
 */
@Schema(name = "BreakdownResponse",
        description = "Suggested sub-issues for a parent issue. ai-service does not persist them.")
public record BreakdownResponse(
        /** AI conversation id (created on first call, reused afterwards). */
        UUID conversationId,
        /** Parent issue id the sub-issues were generated for. */
        UUID issueId,
        /** Suggested sub-issues for the parent issue. */
        List<GenerateIssuesResponse.SuggestedIssue> subIssues,
        /** Provider tag, e.g. openai / ollama / stub. */
        String provider,
        /** Model name reported by ai-service config. */
        String model,
        /** Total tokens reported by the provider; may be null. */
        Integer totalTokens
) {
}
