package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A comment on an issue, returned by the issue comment endpoints under {@code /api/v1}: create
 * ({@code POST /issues/{issueId}/comments}), list ({@code GET /issues/{issueId}/comments}), update
 * ({@code PATCH /comments/{commentId}}), and restore ({@code POST /comments/{commentId}/restore}).
 *
 * @param id           comment id
 * @param issueId      id of the parent issue
 * @param author       author of the comment
 * @param content      the comment text
 * @param mentions     users mentioned in the comment
 * @param reactions    emoji reactions on the comment
 * @param createdAt    when the comment was created
 * @param updatedAt    when the comment was last updated
 */
@Schema(description = "CommentResponse")
public record CommentResponse(
    UUID id,
    UUID issueId,
    AuthorVO author,
    String content,
    List<MentionVO> mentions,
    List<ReactionVO> reactions,
    LocalDateTime createdAt,
    LocalDateTime updatedAt
) {
    @Schema(description = "AuthorVO")
public record AuthorVO(UUID userId, String displayName) {}
    @Schema(description = "MentionVO")
public record MentionVO(UUID userId, String displayName) {}
    @Schema(description = "ReactionVO")
public record ReactionVO(UUID userId, String displayName, String emoji, LocalDateTime createdAt) {}
}
