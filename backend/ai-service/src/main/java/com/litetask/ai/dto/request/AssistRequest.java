package com.litetask.ai.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.UUID;

/**
 * Request body for the free-form AI assist endpoint. Carries the caller's prompt plus
 * optional workspace/project scoping and an optional conversation to continue.
 */
@Schema(name = "AssistRequest", description = "Free-form AI assist input")
public record AssistRequest(
        @Schema(description = "User prompt", maxLength = 4000, requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank @Size(max = 4000) String prompt,

        @Schema(description = "Optional workspace scope")
        UUID workspaceId,

        @Schema(description = "Optional project scope; if present, project membership is required")
        UUID projectId,

        @Schema(description = "Optional existing conversation id to continue. The server enforces ownership.")
        UUID conversationId
) {
}
