package com.litetask.ai.rag;

import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Handles a parsed lifecycle event (task card F #4, #7, #8, #12) by applying the version-guarded
 * state, then dispatching the matching RAG scope operation.
 *
 * <ul>
 *   <li>DELETED (soft-delete) - drop the scope's RAG vectors immediately so deleted content is no
 *       longer retrievable (plan §3.5). Issue scope delete also drops the issue's Comments
 *       (matched by {@code metadata.issueId}).</li>
 *   <li>RESTORED - reindex the scope (Issue + its Comments / the whole Project / the Workspace) via
 *       {@link RagReindexService}'s shared core orchestration.</li>
 *   <li>PURGED - idempotent scope delete (vectors were already dropped on soft-delete; this is the
 *       "ensure no residual" pass) PLUS {@link AiConversationCleanupService} removes the scoped
 *       ai_conversations / ai_messages and minimizes ai_usage_logs.</li>
 * </ul>
 *
 * <p>The version guard runs as a SINGLE atomic decision (plan §4.8 / §10.3, task card F #5):
 * {@link RagLifecycleStateService#applyAndCheckAuthority} upserts the watermark (strictly-newer-wins)
 * AND returns whether THIS event is authoritative - i.e. the stored watermark equals this event's
 * version after the upsert. The handler runs the side effect ONLY when authoritative:
 * <ul>
 *   <li>a newer/first event applies and is authoritative (run the side effect);</li>
 *   <li>a retry (same version, a previous attempt failed) is a no-op write but STILL authoritative, so
 *       it re-runs the idempotent side effect (the lost-side-effect fix - the watermark is NOT a
 *       "skip on second sight" gate);</li>
 *   <li>a stale event (a newer delete/restore/purge has since landed) is not authoritative and is
 *       skipped - so a delayed {@code DELETED} arriving after a {@code RESTORED} cannot delete the
 *       restored vectors.</li>
 * </ul>
 * True duplicates (same eventId already consumed) never reach {@link #handle} - the consumer's
 * {@code consumed_events} claim rejects them first. Side effects (scope delete / reindex /
 * conversation cleanup) are idempotent, so re-running on retry is safe. The side effects' own guards
 * ({@code *IfCurrent} EXISTS-conditioned delete for DELETED/PURGED; the index-guard for RESTORED
 * reindex) are the final defense for a newer event landing between the authority decision and the
 * side effect.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagLifecycleHandler {

    private final RagLifecycleStateService lifecycleStateService;
    private final RagRecordMaintenanceRepository maintenanceRepository;
    private final RagReindexService ragReindexService;
    private final AiConversationCleanupService conversationCleanupService;

    /**
     * Dispatch a parsed lifecycle event: normalize the resource type and operation, apply the single
     * version-guarded authority decision, then run the matching scope operation (vector delete /
     * reindex / purge + conversation cleanup) only when the event is authoritative. Unsupported
     * resource types / operations are logged and ignored.
     */
    public void handle(RagLifecycleEvent event) {
        String resourceType = normalizeType(event.resourceType());
        if (resourceType == null) {
            log.warn("ignoring lifecycle event with unsupported resourceType={} eventId={}",
                    event.resourceType(), event.eventId());
            return;
        }
        String operation = event.operation() == null ? "" : event.operation().toUpperCase();
        if (!isSupportedOperation(operation)) {
            log.info("ignoring lifecycle event with unknown operation={} type={} id={}",
                    operation, resourceType, event.resourceId());
            return;
        }

        // Single ordering gate (plan §4.8 / §10.3, task card F #5): apply the watermark AND decide
        // whether THIS event is authoritative in one step. A newer/first event applies and is
        // authoritative; a retry (same version, a previous attempt failed) is a no-op write but still
        // authoritative (it re-runs the idempotent side effect - the lost-side-effect fix); a stale
        // event (a newer event has superseded) is not authoritative and is skipped. The return value
        // IS used to gate the side effect (blocking review issue #1). The side effects' own guards
        // (*IfCurrent EXISTS-conditioned delete; index-guard) remain as the final defense for a newer
        // event landing between this decision and the side effect.
        if (!lifecycleStateService.applyAndCheckAuthority(
                resourceType, event.resourceId(), event.workspaceId(), event.projectId(),
                event.lifecycleVersion(), operation)) {
            log.info("ignoring superseded lifecycle event type={} resourceId={} version={}",
                    resourceType, event.resourceId(), event.lifecycleVersion());
            return;
        }

        switch (operation) {
            case "DELETED" -> handleDeleted(resourceType, event);
            case "RESTORED" -> handleRestored(resourceType, event);
            case "PURGED" -> handlePurged(resourceType, event);
            default -> log.info("no action for lifecycle operation={} type={} id={}",
                    operation, resourceType, event.resourceId());
        }
    }

    private static boolean isSupportedOperation(String operation) {
        return "DELETED".equals(operation) || "RESTORED".equals(operation) || "PURGED".equals(operation);
    }

    private void handleDeleted(String resourceType, RagLifecycleEvent event) {
        int deleted = scopeDelete(resourceType, event.resourceId(), event.lifecycleVersion());
        log.info("rag scope delete on DELETED type={} resourceId={} version={} deleted={}",
                resourceType, event.resourceId(), event.lifecycleVersion(), deleted);
    }

    private void handleRestored(String resourceType, RagLifecycleEvent event) {
        // Propagate lifecycleVersion (plan §10.3, blocking issue #2): the reindex carries a
        // LifecycleGuard so a stale restore job (e.g. RESTORED v2 retrying after RESTORED v4) skips
        // instead of overwriting newer vectors.
        switch (resourceType) {
            case RagLifecycleStateService.RESOURCE_ISSUE -> ragReindexService.reindexIssueScope(
                    event.resourceId(), event.projectId(), event.workspaceId(), event.actorId(),
                    event.lifecycleVersion());
            case RagLifecycleStateService.RESOURCE_PROJECT -> ragReindexService.reindexProjectCore(
                    event.resourceId(), event.actorId(), event.lifecycleVersion());
            case RagLifecycleStateService.RESOURCE_WORKSPACE -> ragReindexService.reindexWorkspaceScope(
                    event.resourceId(), event.actorId(), event.lifecycleVersion());
            default -> log.info("no restore action for resourceType={}", resourceType);
        }
        log.info("rag scope reindex on RESTORED type={} resourceId={} actorId={} version={}",
                resourceType, event.resourceId(), event.actorId(), event.lifecycleVersion());
    }

    private void handlePurged(String resourceType, RagLifecycleEvent event) {
        // Idempotent scope delete (vectors usually already gone from soft-delete) + conversation cleanup.
        // The scope delete is version-conditioned so a delayed PURGED cannot wipe vectors rebuilt by a
        // newer RESTORED (same race fix as handleDeleted).
        int deleted = scopeDelete(resourceType, event.resourceId(), event.lifecycleVersion());
        conversationCleanupService.cleanupPurged(resourceType, event.resourceId());
        log.info("rag scope delete + conversation cleanup on PURGED type={} resourceId={} version={} deleted={}",
                resourceType, event.resourceId(), event.lifecycleVersion(), deleted);
    }

    /**
     * Version-conditioned scope delete. The {@code DELETE ... AND EXISTS (... lifecycle_version = ?)}
     * makes the delete atomic with the watermark check: if a newer lifecycle event has superseded
     * (advanced the watermark past {@code lifecycleVersion}), the EXISTS is false and no rows are
     * touched - so a delayed DELETED/PURGED cannot wipe vectors a newer RESTORED just rebuilt.
     */
    private int scopeDelete(String resourceType, UUID resourceId, long lifecycleVersion) {
        return switch (resourceType) {
            case RagLifecycleStateService.RESOURCE_ISSUE ->
                    maintenanceRepository.deleteIssueScopeIfCurrent(resourceId, lifecycleVersion);
            case RagLifecycleStateService.RESOURCE_PROJECT ->
                    maintenanceRepository.deleteByProjectIfCurrent(resourceId, lifecycleVersion);
            case RagLifecycleStateService.RESOURCE_WORKSPACE ->
                    maintenanceRepository.deleteByWorkspaceIfCurrent(resourceId, lifecycleVersion);
            default -> 0;
        };
    }

    private static String normalizeType(String resourceType) {
        if (resourceType == null) {
            return null;
        }
        String upper = resourceType.toUpperCase();
        return switch (upper) {
            case RagLifecycleStateService.RESOURCE_ISSUE,
                    RagLifecycleStateService.RESOURCE_PROJECT,
                    RagLifecycleStateService.RESOURCE_WORKSPACE -> upper;
            default -> null;
        };
    }
}
