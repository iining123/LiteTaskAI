package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/v1/comments/{commentId}/reactions} (add comment reaction):
 * specifies the emoji to attach as a reaction to a comment.
 */
@Schema(description = "AddReactionRequest")
public record AddReactionRequest(
    /** Emoji to add as the reaction. */
    @NotBlank(message = "Emoji cannot be blank")
    @Size(max = 32, message = "Emoji must be at most 32 characters")
    String emoji
) {}
