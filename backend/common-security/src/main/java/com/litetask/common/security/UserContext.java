package com.litetask.common.security;

/**
 * Thread-local storage for the {@link CurrentUser} of the request being served by the
 * current thread.
 *
 * <p>The value is held in a {@link ThreadLocal} so each request thread carries its own
 * caller without any explicit passing of context through method signatures. It must be
 * cleared when the request finishes - typically in a servlet filter's {@code finally}
 * block - otherwise a reused (pooled) thread would leak the previous caller's identity
 * into the next request. {@link #clear()} calls {@code ThreadLocal.remove()}, which also
 * prevents the value from lingering on pooled threads.</p>
 *
 * <p>Prefer {@link UserContextHolder} as the entry point; this class exposes the raw
 * static operations it delegates to.</p>
 */
public class UserContext {
    /**
     * Holds the current user for the executing thread; initially empty.
     */
    private static final ThreadLocal<CurrentUser> USER_HOLDER = new ThreadLocal<>();

    /**
     * Binds the given user to the current thread, replacing any previously bound value.
     *
     * @param user the user to associate with the current request, or {@code null} to clear
     *             the binding
     */
    public static void setCurrentUser(CurrentUser user) {
        USER_HOLDER.set(user);
    }

    /**
     * Returns the user bound to the current thread.
     *
     * @return the current {@link CurrentUser}, or {@code null} if none has been bound
     *         (e.g. the request did not carry identity headers or the context was cleared)
     */
    public static CurrentUser getCurrentUser() {
        return USER_HOLDER.get();
    }

    /**
     * Removes the current thread's binding entirely. Must be called when the request ends,
     * e.g. from a filter's {@code finally} block, so no user data leaks between requests
     * that share a thread.
     */
    public static void clear() {
        USER_HOLDER.remove();
    }
}
