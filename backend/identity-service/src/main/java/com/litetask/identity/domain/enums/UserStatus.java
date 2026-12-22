package com.litetask.identity.domain.enums;

/**
 * Lifecycle state of a user account.
 *
 * <p>{@link #ACTIVE} — the account may log in and obtain or refresh tokens.
 * <p>{@link #DISABLED} — the account is rejected at login and at refresh-token rotation.
 */
public enum UserStatus {
    ACTIVE,
    DISABLED
}
