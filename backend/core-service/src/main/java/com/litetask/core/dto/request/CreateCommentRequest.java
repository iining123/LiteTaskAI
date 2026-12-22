package com.litetask.core.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/issues/{issueId}/comments} (create issue comment):
 * carries the comment content and the users explicitly mentioned in it.
 */
@Schema(description = "CreateCommentRequest")
public record CreateCommentRequest(
    /** Comment body text. */
    @NotBlank(message = "Content cannot be blank")
    @Size(max = 10000, message = "Content must be at most 10000 characters")
    String content,

    // MVP: frontend passes explicit mention ids; backend validates membership and
    // also parses @[Name](user:uuid) from the text as a fallback.
    List<UUID> mentionedUserIds
) {}
