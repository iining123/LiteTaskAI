/* eslint-disable react-refresh/only-export-components -- pure helpers are exported for unit tests */
import { useCallback, useEffect, useMemo, useState } from "react";
import {
  ArrowRightOutlined,
  BellOutlined,
  CheckOutlined,
  InboxOutlined,
  MessageOutlined,
  ReloadOutlined,
  UserAddOutlined,
} from "@ant-design/icons";
import { message } from "antd";
import { useNavigate } from "react-router-dom";

import {
  broadcastUnreadNotificationCount,
  getUnreadNotificationCount,
  listNotifications,
  markAllNotificationsRead,
  markNotificationRead,
  type NotificationItem,
} from "../api/notificationApi";
import { parseUtcDate } from "../utils/dateTime";
import styles from "./InboxPage.module.css";

/**
 * Notifications inbox: list, pagination, mark-read, and unread-count sync.
 * Optimistic updates roll back on failure.
 */

const PAGE_SIZE = 20;

const notificationPresentation = {
  ISSUE_ASSIGNED: {
    icon: UserAddOutlined,
    className: "typeAssignment",
    fallbackTitle: "You were assigned to an issue",
  },
  COMMENT_MENTIONED: {
    icon: MessageOutlined,
    className: "typeMention",
    fallbackTitle: "You were mentioned in a comment",
  },
  ISSUE_STATE_CHANGED: {
    icon: ArrowRightOutlined,
    className: "typeState",
    fallbackTitle: "An issue state changed",
  },
};

/**
 * Formats a UTC timestamp as a relative string ("3 hours ago", "yesterday").
 * Returns an empty string for unparseable input.
 */
export function formatRelativeTime(value: string) {
  const timestamp = parseUtcDate(value).getTime();
  if (!Number.isFinite(timestamp)) {
    return "";
  }

  const seconds = Math.round((timestamp - Date.now()) / 1000);
  const formatter = new Intl.RelativeTimeFormat("en", { numeric: "auto" });
  const units: Array<[Intl.RelativeTimeFormatUnit, number]> = [
    ["year", 31_536_000],
    ["month", 2_592_000],
    ["week", 604_800],
    ["day", 86_400],
    ["hour", 3_600],
    ["minute", 60],
  ];

  for (const [unit, unitSeconds] of units) {
    if (Math.abs(seconds) >= unitSeconds) {
      return formatter.format(Math.round(seconds / unitSeconds), unit);
    }
  }

  return formatter.format(seconds, "second");
}

/** Returns `error.message` when available, otherwise the given fallback. */
export function errorMessage(error: unknown, fallback: string) {
  if (error instanceof Error && error.message) {
    return error.message;
  }
  return fallback;
}

function InboxPage() {
  const navigate = useNavigate();
  const [notifications, setNotifications] = useState<NotificationItem[]>([]);
  const [unreadCount, setUnreadCount] = useState(0);
  const [page, setPage] = useState(1);
  const [hasNext, setHasNext] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadingMore, setLoadingMore] = useState(false);
  const [markingAll, setMarkingAll] = useState(false);
  const [readingIds, setReadingIds] = useState<Set<string>>(new Set());
  const [loadError, setLoadError] = useState<string>();

  const loadInbox = useCallback(async () => {
    setLoading(true);
    setLoadError(undefined);
    try {
      const [notificationPage, unread] = await Promise.all([
        listNotifications({ page: 1, size: PAGE_SIZE }),
        getUnreadNotificationCount(),
      ]);
      setNotifications(notificationPage.items ?? []);
      setPage(1);
      setHasNext(Boolean(notificationPage.hasNext));
      setUnreadCount(unread.count ?? 0);
    } catch (error) {
      setLoadError(errorMessage(error, "Failed to load notifications."));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadInbox();
  }, [loadInbox]);

  useEffect(() => {
    if (!loading) {
      broadcastUnreadNotificationCount(unreadCount);
    }
  }, [loading, unreadCount]);

  const loadMore = async () => {
    if (loadingMore || !hasNext) {
      return;
    }

    setLoadingMore(true);
    try {
      const nextPage = page + 1;
      const result = await listNotifications({
        page: nextPage,
        size: PAGE_SIZE,
      });
      setNotifications((current) => {
        const knownIds = new Set(current.map((item) => item.id));
        return [
          ...current,
          ...(result.items ?? []).filter((item) => !knownIds.has(item.id)),
        ];
      });
      setPage(nextPage);
      setHasNext(Boolean(result.hasNext));
    } catch (error) {
      message.error(errorMessage(error, "Failed to load more notifications."));
    } finally {
      setLoadingMore(false);
    }
  };

  const markRead = async (notification: NotificationItem) => {
    if (notification.read || readingIds.has(notification.id)) {
      return true;
    }

    setReadingIds((current) => new Set(current).add(notification.id));
    setNotifications((current) =>
      current.map((item) =>
        item.id === notification.id ? { ...item, read: true } : item
      )
    );
    setUnreadCount((current) => Math.max(0, current - 1));

    try {
      await markNotificationRead(notification.id);
      return true;
    } catch (error) {
      setNotifications((current) =>
        current.map((item) =>
          item.id === notification.id ? { ...item, read: false } : item
        )
      );
      setUnreadCount((current) => current + 1);
      message.error(errorMessage(error, "Failed to mark notification as read."));
      return false;
    } finally {
      setReadingIds((current) => {
        const next = new Set(current);
        next.delete(notification.id);
        return next;
      });
    }
  };

  const openNotification = async (notification: NotificationItem) => {
    const marked = await markRead(notification);
    if (!marked || !notification.projectId) {
      return;
    }
    navigate(`/projects/${notification.projectId}/board`);
  };

  const markAllRead = async () => {
    if (markingAll || unreadCount === 0) {
      return;
    }

    setMarkingAll(true);
    const previousNotifications = notifications;
    const previousUnreadCount = unreadCount;
    setNotifications((current) =>
      current.map((item) => ({ ...item, read: true }))
    );
    setUnreadCount(0);

    try {
      await markAllNotificationsRead();
      message.success("All notifications marked as read.");
    } catch (error) {
      setNotifications(previousNotifications);
      setUnreadCount(previousUnreadCount);
      message.error(errorMessage(error, "Failed to mark all notifications as read."));
    } finally {
      setMarkingAll(false);
    }
  };

  const visibleUnreadCount = useMemo(
    () => notifications.filter((item) => !item.read).length,
    [notifications]
  );

  return (
    <div className={styles.page}>
      <div className={styles.panel}>
        <header className={styles.header}>
          <div className={styles.titleGroup}>
            <BellOutlined className={styles.bellIcon} />
            <h2>Notifications</h2>
            {unreadCount > 0 ? (
              <span className={styles.newBadge}>{unreadCount} new</span>
            ) : null}
          </div>

          <button
            className={styles.markReadButton}
            type="button"
            disabled={markingAll || unreadCount === 0}
            onClick={() => void markAllRead()}
          >
            <CheckOutlined />
            {markingAll ? "Marking…" : "Mark all as read"}
          </button>
        </header>

        {loading ? (
          <div className={styles.loadingState} aria-live="polite">
            <span className={styles.spinner} />
            Loading notifications…
          </div>
        ) : loadError ? (
          <div className={styles.stateCard} role="alert">
            <ReloadOutlined className={styles.stateIcon} />
            <h3>Couldn&apos;t load your inbox</h3>
            <p>{loadError}</p>
            <button type="button" onClick={() => void loadInbox()}>
              Try again
            </button>
          </div>
        ) : notifications.length === 0 ? (
          <div className={styles.stateCard}>
            <InboxOutlined className={styles.stateIcon} />
            <h3>You&apos;re all caught up</h3>
            <p>Assignments, mentions, and issue updates will appear here.</p>
          </div>
        ) : (
          <>
            <div className={styles.listSummary}>
              {visibleUnreadCount > 0
                ? `${visibleUnreadCount} unread on this page`
                : "No unread notifications on this page"}
            </div>
            <div className={styles.notificationList}>
              {notifications.map((notification) => {
                const presentation =
                  notificationPresentation[
                    notification.type as keyof typeof notificationPresentation
                  ];
                const Icon = presentation?.icon ?? BellOutlined;
                const title =
                  notification.title ||
                  presentation?.fallbackTitle ||
                  "Notification";

                return (
                  <button
                    className={`${styles.notificationCard} ${
                      !notification.read ? styles.unread : ""
                    }`}
                    key={notification.id}
                    type="button"
                    disabled={readingIds.has(notification.id)}
                    onClick={() => void openNotification(notification)}
                    aria-label={`${notification.read ? "" : "Unread: "}${title}`}
                  >
                    <span className={styles.dotSlot}>
                      {!notification.read ? (
                        <span className={styles.unreadDot} />
                      ) : null}
                    </span>

                    <span
                      className={`${styles.typeIcon} ${
                        styles[presentation?.className ?? "typeDefault"]
                      }`}
                    >
                      <Icon />
                    </span>

                    <span className={styles.message}>
                      <strong>{title}</strong>
                      {notification.content ? (
                        <span>{notification.content}</span>
                      ) : null}
                    </span>

                    <time
                      className={styles.time}
                      dateTime={notification.createdAt}
                      title={parseUtcDate(notification.createdAt).toLocaleString()}
                    >
                      {formatRelativeTime(notification.createdAt)}
                    </time>
                  </button>
                );
              })}
            </div>

            {hasNext ? (
              <button
                className={styles.loadMoreButton}
                type="button"
                disabled={loadingMore}
                onClick={() => void loadMore()}
              >
                {loadingMore ? "Loading…" : "Load more"}
              </button>
            ) : null}
          </>
        )}
      </div>
    </div>
  );
}

export default InboxPage;
