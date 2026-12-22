package com.litetask.infra.application.objectcleanup;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.mq.MqConstants;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Consumes a Core {@code *.purged} lifecycle event and enqueues durable S3-cleanup tasks for every
 * file asset under the purged parent (plan §9.4, blocking issue #4).
 *
 * <p>On {@code workspace.purged} / {@code project.purged} / {@code issue.purged} this soft-deletes
 * the affected {@code file_bindings} / {@code file_assets} / {@code project_documents} and inserts
 * one {@code object_cleanup_tasks} row per asset (deduped by the unique {@code (bucket, object_key)}
 * index). The soft-delete is required: {@link ObjectCleanupService#processOne}'s active-binding guard
 * blocks while any binding is active, and {@link ObjectCleanupTransactionService#finalizeCompleted}
 * only hard-deletes rows with {@code deleted_at IS NOT NULL} - so the cleanup job can neither delete
 * the S3 object nor the metadata unless this service soft-deletes them first.
 *
 * <p>{@code deleted_by = NULL} (system purge, no actor - plan §1.5); {@code purge_after = deletedAt}
 * (immediate - the cleanup task drives the deletion, not the row's purge_after). Uses
 * {@link ObjectCleanupMapper} directly rather than {@link ObjectCleanupService} so this service is
 * NOT gated on {@code litetask.retention.object-cleanup.enabled}: purge events still soft-delete +
 * enqueue when the cleanup job is disabled (the tasks simply accumulate PENDING until the job is
 * switched on - plan §16.1 rollout order).
 *
 * <p>Idempotency: {@link ConsumedEventService#claim} gates the whole flow in the SAME transaction as
 * the soft-delete + enqueue, so a failure rolls back the claim and the message retry re-claims. The
 * {@code (bucket, object_key)} unique index and the {@code WHERE deleted_at IS NULL} soft-delete guard
 * are the database-level second layer (plan §9.4) for any redelivery that slips past the ledger.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ObjectCleanupEnqueueService {

    private final FileAssetMapper fileAssetMapper;
    private final FileBindingMapper fileBindingMapper;
    private final ProjectDocumentMapper projectDocumentMapper;
    private final ObjectCleanupMapper objectCleanupMapper;
    private final ConsumedEventService consumedEventService;
    private final RetentionClock retentionClock;

    /**
     * Processes one purge event: claims it on the consumed-events ledger, then soft-deletes + enqueues
     * cleanup for the assets under the purged resource. The claim and the enqueue share one
     * transaction so a mid-processing failure rolls back the claim (the retry re-claims).
     */
    @Transactional
    public void processPurgeEvent(UUID eventId, String eventType, UUID resourceId) {
        if (resourceId == null) {
            log.warn("Ignoring purge event with no resourceId eventId={} type={}", eventId, eventType);
            return;
        }
        if (!consumedEventService.claim(eventId, MqConstants.INFRA_OBJECT_PURGE_CONSUMER, eventType)) {
            log.info("Skipping already-consumed purge event eventId={} type={}", eventId, eventType);
            return;
        }
        switch (eventType == null ? "" : eventType) {
            case MqConstants.WORKSPACE_PURGED_ROUTING_KEY -> enqueueForWorkspace(resourceId);
            case MqConstants.PROJECT_PURGED_ROUTING_KEY -> enqueueForProject(resourceId);
            case MqConstants.ISSUE_PURGED_ROUTING_KEY -> enqueueForIssue(resourceId);
            default -> log.warn("Ignoring unsupported purge eventType={} eventId={}", eventType, eventId);
        }
    }

    private void enqueueForWorkspace(UUID workspaceId) {
        List<FileAssetEntity> assets = fileAssetMapper.selectAllByWorkspace(workspaceId);
        if (assets.isEmpty()) {
            return;
        }
        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        fileBindingMapper.softDeleteAllByWorkspace(workspaceId, now, now, updatedAt);
        projectDocumentMapper.softDeleteAllByWorkspace(workspaceId, now, now, updatedAt);
        fileAssetMapper.softDeleteAllByWorkspace(workspaceId, now, now, updatedAt);
        enqueueAssets(assets, "workspace_purged", now);
    }

    private void enqueueForProject(UUID projectId) {
        List<FileAssetEntity> assets = fileAssetMapper.selectAllByProject(projectId);
        if (assets.isEmpty()) {
            return;
        }
        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        fileBindingMapper.softDeleteAllByProject(projectId, now, now, updatedAt);
        projectDocumentMapper.softDeleteAllByProject(projectId, now, now, updatedAt);
        fileAssetMapper.softDeleteAllByProject(projectId, now, now, updatedAt);
        enqueueAssets(assets, "project_purged", now);
    }

    private void enqueueForIssue(UUID issueId) {
        List<FileAssetEntity> assets = fileAssetMapper.selectIssueAttachmentAssetsByTarget(issueId);
        if (assets.isEmpty()) {
            return;
        }
        Instant now = retentionClock.now();
        LocalDateTime updatedAt = retentionClock.nowLocal();
        fileBindingMapper.softDeleteIssueAttachmentsByTarget(issueId, now, now, updatedAt);
        fileAssetMapper.softDeleteAllByIds(
                assets.stream().map(FileAssetEntity::getId).collect(Collectors.toList()), now, now, updatedAt);
        enqueueAssets(assets, "issue_purged", now);
    }

    private void enqueueAssets(List<FileAssetEntity> assets, String reason, Instant now) {
        int enqueued = 0;
        for (FileAssetEntity asset : assets) {
            // ON CONFLICT (bucket, object_key) DO NOTHING: a repeat purge for the same object is a no-op.
            if (objectCleanupMapper.insertIgnoreOnConflict(
                    UUID.randomUUID(), asset.getId(), asset.getBucket(), asset.getObjectKey(), reason, now) > 0) {
                enqueued++;
            }
        }
        log.info("event=object_cleanup_enqueue_for_purge reason={} assetCount={} enqueued={}",
                reason, assets.size(), enqueued);
    }
}
