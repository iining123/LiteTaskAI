package com.litetask.infra.dto.event;

import java.util.List;
import java.util.UUID;

/**
 * Mirror of {@code core-service}'s {@code CommentEventPayload}.
 */
public record CommentNotificationPayload(
        /** ID of the comment. */
        UUID commentId,
        /** ID of the issue the comment belongs to. */
        UUID issueId,
        /** ID of the workspace containing the issue. */
        UUID workspaceId,
        /** ID of the project containing the issue. */
        UUID projectId,
        /** ID of the user who created the comment. */
        UUID actorId,
        /** Text content of the comment. */
        String content,
        /** IDs of users mentioned in the comment. */
        List<UUID> mentionedUserIds
) {}
