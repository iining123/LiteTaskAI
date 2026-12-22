package com.litetask.ai.rag;

import java.util.UUID;

/**
 * Lifecycle version guard threaded through a restore-driven reindex (plan §10.3, blocking issue #2):
 * the restore event's {@code (resourceType, resourceId, lifecycleVersion)} - the aggregate root whose
 * watermark the reindex was triggered at.
 *
 * <p>Before writing each source, {@code RagIndexService} checks the aggregate root's CURRENT
 * {@code rag.resource_lifecycle_state.lifecycle_version} still equals {@link #version()}. If a newer
 * lifecycle event has superseded (e.g. a RESTORED v2 reindex retrying after RESTORED v4), the stale
 * job skips - it must NOT overwrite v4's vectors with v2's content nor delete v4's newer chunks.
 *
 * <p>Null for non-lifecycle indexes (HTTP manual reindex, {@code rag.*.index} MQ events) - those
 * skip the version check (only the scope-ACTIVE guard applies).
 */
public record LifecycleGuard(String type, UUID resourceId, long version) {
}
