package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body for the update-comment operation. Carries the new text content of an
 * existing issue comment.
 */
@Schema(description = "UpdateCommentRequest")
public record UpdateCommentRequest(
    /** The updated text content of the comment; must not be blank and at most 10000 characters. */
    @NotBlank(message = "Content cannot be blank")
    @Size(max = 10000, message = "Content must be at most 10000 characters")
    String content
) {}
