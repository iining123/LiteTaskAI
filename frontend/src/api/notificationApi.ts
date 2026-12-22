import request from "../utils/request";
import type { PageResult } from "./workspaceApi";

/**
 * Notifications API client.
 *
 * The unread-count badge lives in multiple components at once (header and
 * sidebar), so changes are propagated across the app by dispatching a custom
 * browser event rather than sharing state directly.
 */

/** Custom event name broadcast whenever the unread count changes. */
export const NOTIFICATION_UNREAD_COUNT_EVENT =
  "notifications:unread-count-changed";

export type NotificationType =
  | "ISSUE_ASSIGNED"
  | "COMMENT_MENTIONED"
  | "ISSUE_STATE_CHANGED";

export type NotificationItem = {
  id: string;
  type: NotificationType | string;
  title?: string;
  content?: string;
  targetType?: "ISSUE" | "COMMENT" | string;
  targetId?: string;
  workspaceId?: string;
  projectId?: string;
  actorId?: string;
  read: boolean;
  readAt?: string;
  createdAt: string;
};

/** Lists the current user's notifications, newest first. */
export const listNotifications = (
  params: { page?: number; size?: number } = {}
) => {
  return request.get("/notifications", {
    params: { page: 1, size: 20, ...params },
  }) as Promise<PageResult<NotificationItem>>;
};

/** Returns the total number of unread notifications. */
export const getUnreadNotificationCount = () => {
  return request.get("/notifications/unread-count") as Promise<{
    count: number;
  }>;
};

/** Marks a single notification as read. */
export const markNotificationRead = (notificationId: string) => {
  return request.patch(`/notifications/${notificationId}/read`) as Promise<void>;
};

/** Marks every notification as read. */
export const markAllNotificationsRead = () => {
  return request.patch("/notifications/read-all") as Promise<void>;
};

/**
 * Broadcasts a new unread count to every listener (header badge, sidebar badge).
 * Negative values are clamped to zero.
 */
export function broadcastUnreadNotificationCount(count: number) {
  window.dispatchEvent(
    new CustomEvent<number>(NOTIFICATION_UNREAD_COUNT_EVENT, {
      detail: Math.max(0, count),
    })
  );
}
