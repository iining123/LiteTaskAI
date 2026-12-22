package com.litetask.ai.rag;

import com.litetask.ai.rag.domain.RagLifecycleStateEntity;
import com.litetask.ai.rag.infrastructure.RagLifecycleStateMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

/**
 * Tracks the latest delete/restore/purge lifecycle state ai-service has applied per business
 * resource (plan §4.8 / §10.3, task card F #5, #6).
 *
 * <p>Two responsibilities:
 * <ul>
 *   <li>{@link #applyAndCheckAuthority} - the consumer calls this for every lifecycle event. It upserts
 *       the state row (strictly-newer-wins, via {@link RagLifecycleStateMapper#upsertIfNewer}) and then
 *       returns whether THIS event is <em>authoritative</em> - i.e. the stored watermark equals this
 *       event's version after the upsert. A newer/first event applies and is authoritative; a retry
 *       (same version, a previous attempt failed) is a no-op write but STILL authoritative (it must
 *       re-run the idempotent side effect - the lost-side-effect fix); a stale event (a newer event
 *       has since superseded) is not authoritative and is skipped. This is the single ordering gate
 *       the handler uses to decide whether to run the side effect (plan §4.8 / §10.3, task card F #5).
 *       The decision is correct even though the upsert and the read are two statements: authority is
 *       judged on the post-upsert stored version, so a concurrent newer event landing between them
 *       only makes the read return a higher version -> not authoritative -> correctly skipped. The
 *       side effects' own guards ({@code *IfCurrent} EXISTS-conditioned deletes, the index-guard)
 *       remain as the final defense for a newer event landing between the authority decision and the
 *       side effect.</li>
 *   <li>{@link #isScopeActive} - the RAG index path calls this before writing vectors. It returns
 *       false when any scope ancestor (issue / project / workspace) is in a non-ACTIVE state, so a
 *       stale async index job that completes after a delete cannot revive deleted vectors.</li>
 * </ul>
 *
 * <p>State mapping: DELETED -> {@link #STATE_DELETED}, RESTORED -> {@link #STATE_ACTIVE}, PURGED ->
 * {@link #STATE_PURGED}. {@code resourceType} is normalized to upper-case (the lifecycle payload
 * carries "Issue"/"Project"/"Workspace").
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagLifecycleStateService {

    public static final String STATE_ACTIVE = "ACTIVE";
    public static final String STATE_DELETED = "DELETED";
    public static final String STATE_PURGED = "PURGED";

    /** Resource types stored in {@code rag.resource_lifecycle_state.resource_type} (upper-case). */
    public static final String RESOURCE_ISSUE = "ISSUE";
    public static final String RESOURCE_PROJECT = "PROJECT";
    public static final String RESOURCE_WORKSPACE = "WORKSPACE";

    private final RagLifecycleStateMapper lifecycleStateMapper;

    /**
     * Apply a lifecycle event's state, but only if its version is newer than the stored one. This is
     * the strictly-newer-wins upsert primitive; {@link #applyAndCheckAuthority} wraps it with the
     * authority decision the handler needs.
     *
     * @param operation the lifecycle payload's {@code operation}: DELETED / RESTORED / PURGED.
     * @return true if the event was applied (newer version or first sighting), false if ignored
     *         (the stored version is &ge; the event's - an out-of-order, duplicate, or retry event).
     */
    public boolean applyIfNewer(String resourceType, UUID resourceId, UUID workspaceId, UUID projectId,
                                long lifecycleVersion, String operation) {
        String normalizedType = normalizeResourceType(resourceType);
        if (normalizedType == null) {
            log.warn("ignoring lifecycle event with unknown resourceType={} resourceId={}", resourceType, resourceId);
            return false;
        }
        String state = operationToState(operation);
        int applied = lifecycleStateMapper.upsertIfNewer(
                normalizedType, resourceId, workspaceId, projectId, lifecycleVersion, state, Instant.now());
        if (applied == 0) {
            log.info("ignoring out-of-order/duplicate lifecycle event type={} resourceId={} version={}",
                    normalizedType, resourceId, lifecycleVersion);
        }
        return applied > 0;
    }

    /**
     * Apply a lifecycle event's state and return whether THIS event is <em>authoritative</em> - i.e.
     * whether the handler should run its side effect. This is the single ordering gate
     * ({@link RagLifecycleHandler} no longer ignores the upsert result).
     *
     * <p>Semantics:
     * <ul>
     *   <li>Newer or first sighting: the upsert applies and the stored version becomes
     *       {@code lifecycleVersion} -> authoritative (run the side effect).</li>
     *   <li>Retry (same version, a previous attempt failed): the upsert is a no-op write, but the
     *       stored version still equals {@code lifecycleVersion} -> authoritative (re-run the
     *       idempotent side effect - the lost-side-effect fix; the {@code consumed_events} ledger
     *       filters true duplicates before they reach the handler).</li>
     *   <li>Stale (a newer event has superseded): the upsert is a no-op and the stored version is
     *       greater than {@code lifecycleVersion} -> not authoritative (skip the side effect).</li>
     * </ul>
     *
     * <p>The upsert and the read are two statements, but the decision is correct: authority is judged
     * on the post-upsert stored version, so a concurrent newer event landing between them only makes
     * the read return a higher version -> not authoritative -> correctly skipped. A newer event
     * landing AFTER the authority decision (between this return and the side effect) is caught by the
     * side effect's own guard ({@code *IfCurrent} EXISTS-conditioned delete, or the index-guard).
     *
     * @return true if the handler should run the side effect (newer / first / retry), false if the
     *         event is stale (superseded by a newer one).
     */
    public boolean applyAndCheckAuthority(String resourceType, UUID resourceId, UUID workspaceId, UUID projectId,
                                          long lifecycleVersion, String operation) {
        String normalizedType = normalizeResourceType(resourceType);
        if (normalizedType == null) {
            log.warn("ignoring lifecycle event with unknown resourceType={} resourceId={}", resourceType, resourceId);
            return false;
        }
        String state = operationToState(operation);
        int applied = lifecycleStateMapper.upsertIfNewer(
                normalizedType, resourceId, workspaceId, projectId, lifecycleVersion, state, Instant.now());
        if (applied > 0) {
            // Newer or first sighting - this event is the current watermark.
            return true;
        }
        // No-op write: either a retry (stored == version) or stale (stored > version). Distinguish by
        // reading the current watermark. A retry re-runs the idempotent side effect; a stale event
        // (superseded) is skipped.
        RagLifecycleStateEntity existing = lifecycleStateMapper.findById(normalizedType, resourceId);
        boolean authoritative = existing != null && existing.getLifecycleVersion() == lifecycleVersion;
        if (!authoritative) {
            log.info("ignoring superseded lifecycle event type={} resourceId={} version={} storedVersion={}",
                    normalizedType, resourceId, lifecycleVersion,
                    existing == null ? null : existing.getLifecycleVersion());
        }
        return authoritative;
    }

    /**
     * Whether vectors for a source in this scope may be (re)written. False when any ancestor
     * (issue / project / workspace) is in a non-ACTIVE state; true otherwise (including when no state
     * row exists - a resource that was never deleted is implicitly active).
     */
    public boolean isScopeActive(UUID workspaceId, UUID projectId, UUID issueId) {
        return lifecycleStateMapper.countNonActiveInScope(workspaceId, projectId, issueId) == 0;
    }

    /**
     * Whether the aggregate root's CURRENT lifecycle watermark still equals {@code lifecycleVersion}
     * - i.e. no newer lifecycle event has superseded the one this reindex was triggered at (plan
     * §10.3, blocking issue #2). Used by the restore-reindex index guard: a stale RESTORED v2 job
     * retrying after RESTORED v4 must NOT write (it would overwrite v4's vectors). Returns false when
     * no state row exists (a restore always writes one, so absence means superseded/cleared).
     */
    public boolean isCurrentVersion(String resourceType, UUID resourceId, long lifecycleVersion) {
        RagLifecycleStateEntity existing = find(resourceType, resourceId);
        return existing != null && existing.getLifecycleVersion() == lifecycleVersion;
    }

    /** Read the stored state for a resource (null if none). */
    public RagLifecycleStateEntity find(String resourceType, UUID resourceId) {
        String normalizedType = normalizeResourceType(resourceType);
        if (normalizedType == null) {
            return null;
        }
        return lifecycleStateMapper.findById(normalizedType, resourceId);
    }

    private static String operationToState(String operation) {
        if (operation == null) {
            return STATE_ACTIVE;
        }
        return switch (operation.toUpperCase()) {
            case "DELETED" -> STATE_DELETED;
            case "PURGED" -> STATE_PURGED;
            case "RESTORED" -> STATE_ACTIVE;
            default -> STATE_ACTIVE;
        };
    }

    private static String normalizeResourceType(String resourceType) {
        if (resourceType == null) {
            return null;
        }
        String upper = resourceType.toUpperCase();
        return switch (upper) {
            case RESOURCE_ISSUE, RESOURCE_PROJECT, RESOURCE_WORKSPACE -> upper;
            // The lifecycle payload may carry "Comment"/"Document" for single-source-derived events;
            // the scope state table only tracks the aggregate roots that gate indexing.
            default -> null;
        };
    }
}
