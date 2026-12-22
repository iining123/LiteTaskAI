package com.litetask.infra.domain.file;

/**
 * Status of an {@link ObjectCleanupTaskEntity} (plan §4.7 state machine, extended with the
 * {@link #CONFLICT} terminal state for the active-binding guard in plan §9.5).
 *
 * <p>Stored as the enum name in the {@code object_cleanup_tasks.status} VARCHAR(32) column; the
 * mapper SQL uses the same string literals. Kept as a real enum (not magic strings) so the claim
 * query, the FAILED-vs-DEAD escalation and tests share one source of truth for the valid states.
 *
 * <ul>
 *   <li>{@link #PENDING} - newly enqueued, waiting for the first attempt (next_retry_at NULL = due).</li>
 *   <li>{@link #PROCESSING} - claimed by an instance; {@code lease_until} held. Reclaimable once the
 *       lease expires (lease-timeout recovery).</li>
 *   <li>{@link #FAILED} - a delete attempt failed; waiting to retry at {@code next_retry_at}
 *       (exponential backoff). Claimable when due.</li>
 *   <li>{@link #DEAD} - max retries exhausted; terminal, alert. Never re-claimed.</li>
 *   <li>{@link #COMPLETED} - object deleted + metadata hard-purged; terminal. Never re-claimed.</li>
 *   <li>{@link #CONFLICT} - an active {@code file_binding} still references the object, so deletion is
 *       forbidden; terminal, alert. Never re-claimed (manual intervention).</li>
 * </ul>
 */
public enum ObjectCleanupTaskStatus {
    PENDING,
    PROCESSING,
    FAILED,
    DEAD,
    COMPLETED,
    CONFLICT
}
