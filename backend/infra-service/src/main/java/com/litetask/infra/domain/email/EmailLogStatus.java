package com.litetask.infra.domain.email;

/**
 * Lifecycle of an email log entry (stored in the {@code email_logs.status} column).
 */
public enum EmailLogStatus {
    /** The email is being sent. */
    SENDING,
    /** The email was sent successfully. */
    SUCCESS,
    /** Sending the email failed. */
    FAILED
}
