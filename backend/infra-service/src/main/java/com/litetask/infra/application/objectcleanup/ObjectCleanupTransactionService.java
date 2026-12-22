package com.litetask.infra.application.objectcleanup;

import com.litetask.infra.domain.file.ObjectCleanupTaskEntity;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The two {@code @Transactional} boundaries of the object-cleanup flow, isolated in their own bean so
 * {@link ObjectCleanupService} (which is NOT transactional - it does the S3 call between these two
 * transactions) can call them through Spring's proxy. Calling {@code @Transactional} methods via
 * {@code this.} from the same class would silently bypass the proxy and run without a transaction,
 * which would release the {@code FOR UPDATE SKIP LOCKED} lock between the claim SELECT and the
 * markProcessing UPDATE - breaking the multi-instance guarantee (task card E #2). Mirrors the
 * core-service {@code RetentionPurgeBatchService} pattern (a {@code @Transactional} @Service invoked
 * by the job).
 *
 * <p>{@link #claimTasks} commits BEFORE the S3 {@code deleteObject} runs, so the row lock is not held
 * across the network call (task card E #3). {@link #finalizeCompleted} runs AFTER the S3 delete
 * succeeds and commits the three hard deletes + markCompleted atomically - if the metadata purge
 * fails, the task stays PROCESSING, its lease expires, and a later run re-claims it and re-runs the
 * (idempotent, missing-object-is-success) S3 delete.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "litetask.retention.object-cleanup", name = "enabled", havingValue = "true")
public class ObjectCleanupTransactionService {

    private final ObjectCleanupMapper objectCleanupMapper;

    /**
     * Claims up to {@code limit} due tasks and stamps their lease, in one transaction so the
     * {@code FOR UPDATE SKIP LOCKED} row lock spans the SELECT and the markProcessing UPDATE.
     *
     * @return the claimed tasks (empty = nothing due; the caller stops the run).
     */
    @Transactional
    public List<ObjectCleanupTaskEntity> claimTasks(Instant now, int limit, Duration leaseDuration) {
        List<ObjectCleanupTaskEntity> claimed = objectCleanupMapper.selectClaimableForUpdate(now, limit);
        if (claimed.isEmpty()) {
            return claimed;
        }
        Instant leaseUntil = now.plus(leaseDuration);
        for (ObjectCleanupTaskEntity task : claimed) {
            objectCleanupMapper.markProcessing(task.getId(), leaseUntil, now);
        }
        return claimed;
    }

    /**
     * After the S3 object is gone, hard-purges the matching project_documents / file_bindings /
     * file_assets metadata (deleted_at IS NOT NULL only) and marks the task COMPLETED, in one
     * transaction so a partial metadata purge can never leave the task marked done.
     */
    @Transactional
    public void finalizeCompleted(UUID taskId, String bucket, String objectKey, Instant now) {
        objectCleanupMapper.deleteDocumentsByObject(bucket, objectKey);
        objectCleanupMapper.deleteBindingsByObject(bucket, objectKey);
        objectCleanupMapper.deleteAssetsByObject(bucket, objectKey);
        objectCleanupMapper.markCompleted(taskId, now);
    }
}
