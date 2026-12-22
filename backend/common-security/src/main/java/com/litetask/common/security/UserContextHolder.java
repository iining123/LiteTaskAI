package com.litetask.common.security;

/**
 * Static facade over {@link UserContext} that exposes the current request's
 * {@link CurrentUser} to business code without importing the underlying ThreadLocal
 * machinery.
 *
 * <p>The context is populated by the service entry-point filter (e.g. from the
 * {@code X-User-Id}/{@code X-Username} headers) and must be {@link #clear()}d once the
 * request completes, typically in a filter's {@code finally} block, so identity does not
 * leak across requests handled by the same thread.</p>
 */
public class UserContextHolder {
    /**
     * Returns the current request's user.
     *
     * @return the {@link CurrentUser} bound to the current thread, or {@code null} if none
     *         is bound (e.g. no identity headers were present)
     */
    public static CurrentUser get() {
        return UserContext.getCurrentUser();
    }
    /**
     * Binds the given user to the current thread.
     *
     * @param user the user to associate with the current request; may be {@code null} to
     *             clear the binding
     */
    public static void set(CurrentUser user) {
        UserContext.setCurrentUser(user);
    }
    /**
     * Removes the current thread's user binding so no state leaks between requests.
     */
    public static void clear() {
        UserContext.clear();
    }
}
