package com.litetask.infra.application.deriveddata;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.infra.domain.exportjob.ExportJobEntity;
import com.litetask.infra.infrastructure.mapper.ExportJobMapper;
import com.litetask.infra.infrastructure.mapper.NotificationMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Cleans Infra-owned derived data when a business resource is permanently purged (plan §3.6 / §9.4
 * R5-8). Called by {@link com.litetask.infra.infrastructure.mq.ResourcePurgedConsumer} alongside the
 * file/object cleanup:
 *
 * <ul>
 *   <li><b>notifications</b> referencing the purged resource are physically deleted (the resource is
 *       gone, so the notification's target no longer resolves). workspace/project scope by the
 *       notification's {@code workspace_id}/{@code project_id}; an issue by
 *       {@code target_type='ISSUE' AND target_id}.</li>
 *   <li><b>export_jobs</b> for the purged workspace/project: QUEUED/RUNNING jobs are cancelled
 *       (status -> CANCELLED, "resource purged"); SUCCESS jobs' S3 export object is enqueued for
 *       durable cleanup via {@link ObjectCleanupMapper}. Exports are project-scoped, so
 *       {@code issue.purged} does not touch them.</li>
 * </ul>
 *
 * <p>Uses raw SQL mapper methods (not Wrappers) so the cleanup is unit-testable without the
 * MyBatis-Plus lambda cache. Idempotent: re-running on an already-purged scope deletes 0 rows,
 * cancels 0 jobs (the status guard excludes already-CANCELLED), and the object-cleanup enqueue is
 * deduped by the {@code (bucket, object_key)} unique index.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DerivedDataCleanupService {

    private static final String PURGE_REASON = "resource purged";
    private static final String EXPORT_REASON = "export_purged";

    private final NotificationMapper notificationMapper;
    private final ExportJobMapper exportJobMapper;
    private final ObjectCleanupMapper objectCleanupMapper;
    private final RetentionClock retentionClock;

    /**
     * Cleans Infra-owned derived data for a purged resource, dispatched on the purge event type:
     * {@code workspace.purged} / {@code project.purged} delete the scope's notifications and cancel
     * or enqueue-cleanup its export jobs; {@code issue.purged} only deletes the issue's
     * notifications. Unsupported event types are ignored.
     *
     * @param eventType the purge event type; anything other than the three supported values is a no-op
     * @param resourceId id of the purged resource; a null value is a no-op
     */
    @Transactional
    public void cleanupPurged(String eventType, UUID resourceId) {
        if (resourceId == null) {
            return;
        }
        switch (eventType == null ? "" : eventType) {
            case "workspace.purged" -> cleanupWorkspace(resourceId);
            case "project.purged" -> cleanupProject(resourceId);
            case "issue.purged" -> {
                int notifications = notificationMapper.deleteByIssueTarget(resourceId);
                log.info("derived-data cleanup issue.purged issueId={} notifications={}", resourceId, notifications);
            }
            default -> { /* unsupported event type - ignore */ }
        }
    }

    private void cleanupWorkspace(UUID workspaceId) {
        int notifications = notificationMapper.deleteByWorkspace(workspaceId);
        int cancelled = exportJobMapper.cancelByWorkspace(workspaceId, PURGE_REASON, retentionClock.nowLocal());
        int enqueued = enqueueExportObjectCleanup(exportJobMapper.selectSuccessByWorkspace(workspaceId));
        log.info("derived-data cleanup workspace.purged workspaceId={} notifications={} exportCancelled={} exportObjectsEnqueued={}",
                workspaceId, notifications, cancelled, enqueued);
    }

    private void cleanupProject(UUID projectId) {
        int notifications = notificationMapper.deleteByProject(projectId);
        int cancelled = exportJobMapper.cancelByProject(projectId, PURGE_REASON, retentionClock.nowLocal());
        int enqueued = enqueueExportObjectCleanup(exportJobMapper.selectSuccessByProject(projectId));
        log.info("derived-data cleanup project.purged projectId={} notifications={} exportCancelled={} exportObjectsEnqueued={}",
                projectId, notifications, cancelled, enqueued);
    }

    /** Enqueues a durable S3-cleanup task for each completed export's object (deduped by bucket+objectKey). */
    private int enqueueExportObjectCleanup(List<ExportJobEntity> completed) {
        Instant now = retentionClock.now();
        int enqueued = 0;
        for (ExportJobEntity job : completed) {
            if (objectCleanupMapper.insertIgnoreOnConflict(UUID.randomUUID(), job.getFileId(),
                    job.getBucket(), job.getObjectKey(), EXPORT_REASON, now) > 0) {
                enqueued++;
            }
        }
        return enqueued;
    }
}
