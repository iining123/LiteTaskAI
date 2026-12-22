package com.litetask.infra.controller;

import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.notification.NotificationApplicationService;
import com.litetask.infra.dto.response.NotificationResponse;
import com.litetask.infra.dto.response.UnreadCountResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * User notification-inbox endpoints under {@code /api/v1/notifications}. All operations are scoped
 * to the current authenticated user.
 *
 * <ul>
 *   <li>{@code GET   /api/v1/notifications} — paginated inbox, newest first.</li>
 *   <li>{@code GET   /api/v1/notifications/unread-count} — number of unread notifications.</li>
 *   <li>{@code PATCH /api/v1/notifications/{notificationId}/read} — marks one notification read.</li>
 *   <li>{@code PATCH /api/v1/notifications/read-all} — marks all of the caller's notifications
 *       read.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
@Tag(name = "Infra - Notifications", description = "User notification inbox APIs")
public class NotificationController {

    private final NotificationApplicationService notificationApplicationService;

    @GetMapping
    @Operation(summary = "List notifications")
    public ApiResponse<PageResult<NotificationResponse>> list(
            @Parameter(description = "Page number starting from 1") @RequestParam(value = "page", defaultValue = "1") int page,
            @Parameter(description = "Page size") @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.success(notificationApplicationService.listNotifications(page, size));
    }

    @GetMapping("/unread-count")
    @Operation(summary = "Get unread notification count")
    public ApiResponse<UnreadCountResponse> unreadCount() {
        return ApiResponse.success(new UnreadCountResponse(notificationApplicationService.countUnread()));
    }

    @PatchMapping("/{notificationId}/read")
    @Operation(summary = "Mark notification read")
    public ApiResponse<Void> markRead(@Parameter(description = "Notification id") @PathVariable UUID notificationId) {
        notificationApplicationService.markRead(notificationId);
        return ApiResponse.success(null);
    }

    @PatchMapping("/read-all")
    @Operation(summary = "Mark all notifications read")
    public ApiResponse<Void> markAllRead() {
        notificationApplicationService.markAllRead();
        return ApiResponse.success(null);
    }
}
