package com.litetask.ai.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Request body for the AI issue generation operation. Describes a requirement to be
 * broken down into a suggested issue list for a target project.
 */
@Schema(name = "GenerateIssuesRequest", description = "Generate-issues input")
public record GenerateIssuesRequest(
        @Schema(description = "Target project id", requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull UUID projectId,

        @Schema(description = "Free-form requirement to break down", maxLength = 4000,
                requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank @Size(max = 4000) String requirement,

        @Schema(description = "Approximate number of issues to suggest, 1..20", example = "5")
        Integer expectedCount
) {
}
