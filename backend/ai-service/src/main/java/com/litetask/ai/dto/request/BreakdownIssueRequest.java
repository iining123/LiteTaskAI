package com.litetask.ai.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Request body for the AI sub-issue breakdown operation. Supplies an optional free-form
 * hint and an optional cap on the number of suggested sub-issues.
 */
@Schema(name = "BreakdownIssueRequest", description = "Optional hint and sub-issue cap for breakdown")
public record BreakdownIssueRequest(
        @Schema(description = "Caller-supplied free-form hint", maxLength = 1000)
        @Size(max = 1000) String hint,

        @Schema(description = "Maximum number of sub-issues to suggest, 1..15", example = "5")
        Integer maxSubIssues
) {
}
