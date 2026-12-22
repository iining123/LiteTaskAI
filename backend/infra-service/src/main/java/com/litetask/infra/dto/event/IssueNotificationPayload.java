package com.litetask.infra.dto.event;

import java.util.List;
import java.util.UUID;

/**
 * Mirror of {@code core-service}'s {@code IssueEventPayload}, deserialized from the
 * {@code payload} node of a consumed notification event. Kept as a local record so infra does not
 * depend on core's DTO package.
 */
public record IssueNotificationPayload(
        /** ID of the issue the event concerns. */
        UUID issueId,
        /** ID of the workspace containing the issue. */
        UUID workspaceId,
        /** ID of the project containing the issue. */
        UUID projectId,
        /** ID of the user who performed the action. */
        UUID actorId,
        /** Title of the issue. */
        String title,
        /** Priority of the issue. */
        String priority,
        /** Current state ID of the issue. */
        UUID stateId,
        /** Previous state ID, when a state transition occurred. */
        UUID oldStateId,
        /** New state ID, when a state transition occurred. */
        UUID newStateId,
        /** IDs of the issue's assignees. */
        List<UUID> assigneeIds,
        /** IDs of the labels applied to the issue. */
        List<UUID> labelIds
) {}
