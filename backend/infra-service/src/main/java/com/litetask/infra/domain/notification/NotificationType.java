package com.litetask.infra.domain.notification;

/**
 * Notification categories produced from consumed MQ events.
 */
public enum NotificationType {
    /** An issue was assigned to a user. */
    ISSUE_ASSIGNED,
    /** A user was mentioned in a comment. */
    COMMENT_MENTIONED,
    /** An issue's state was changed. */
    ISSUE_STATE_CHANGED
}
