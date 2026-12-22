package com.litetask.core.domain.comment;

/**
 * Why a user ended up subscribed to an issue. issue_subscribers enforces
 * UNIQUE(issue_id, user_id), so this records the first reason a subscription
 * was created — subsequent subscribe() calls are no-ops.
 */
public enum SubscribeSource {
    /** Subscribed because the user created the issue. */
    CREATOR,
    /** Subscribed because the user is assigned to the issue. */
    ASSIGNEE,
    /** Subscribed because the user commented on the issue. */
    COMMENTER,
    /** Subscribed because the user was mentioned in an issue comment. */
    MENTIONED,
    /** Subscribed via an explicit manual action. */
    MANUAL
}
