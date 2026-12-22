package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A single notification in the current user's inbox: type, title/content, the target resource it
 * points at, the actor who triggered it, and its read state and timestamps.
 *
 * <p>Produced by {@code GET /api/v1/notifications} ({@code NotificationController#list}) for the
 * paged notification inbox.
 */
@Schema(description = "NotificationResponse")
public record NotificationResponse(
        UUID id,
        String type,
        String title,
        String content,
        String targetType,
        UUID targetId,
        UUID workspaceId,
        UUID projectId,
        UUID actorId,
        boolean read,
        LocalDateTime readAt,
        LocalDateTime createdAt
) {}
