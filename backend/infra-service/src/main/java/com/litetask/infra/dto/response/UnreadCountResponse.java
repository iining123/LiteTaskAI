package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * The number of unread notifications in the current user's inbox.
 *
 * <p>Produced by {@code GET /api/v1/notifications/unread-count}
 * ({@code NotificationController#unreadCount}).
 */
@Schema(description = "UnreadCountResponse")
public record UnreadCountResponse(long count) {}
