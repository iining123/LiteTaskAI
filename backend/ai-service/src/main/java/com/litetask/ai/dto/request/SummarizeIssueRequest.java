package com.litetask.ai.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Caller may pass extra free-form context (e.g. concatenated comments) for the
 * summarize endpoint. The canonical issue title and description are always fetched
 * from core-service to prevent prompt-injection through caller-supplied content.
 */
@Schema(name = "SummarizeIssueRequest",
        description = "Optional free-form comments supplied by the caller. Title and description always come from core-service.")
public record SummarizeIssueRequest(
        @Schema(description = "Concatenated recent comments to include in the summary", maxLength = 8000)
        @Size(max = 8000) String comments
) {
}
