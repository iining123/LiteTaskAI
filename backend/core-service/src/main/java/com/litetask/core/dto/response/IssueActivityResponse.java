package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One entry in an issue's activity history, returned by
 * {@code GET /api/v1/issues/{issueId}/activities}.
 *
 * @param id           activity entry id
 * @param issueId      id of the issue the activity belongs to
 * @param actor        user who performed the change
 * @param activityType type of the change
 * @param oldValue     value before the change
 * @param newValue     value after the change
 * @param metadata     optional extra metadata for the activity
 * @param createdAt    when the activity occurred
 */
@Schema(description = "IssueActivityResponse")
public record IssueActivityResponse(
    UUID id,
    UUID issueId,
    ActorVO actor,
    String activityType,
    String oldValue,
    String newValue,
    String metadata,
    LocalDateTime createdAt
) {
    @Schema(description = "ActorVO")
public record ActorVO(UUID userId, String displayName) {}
}
