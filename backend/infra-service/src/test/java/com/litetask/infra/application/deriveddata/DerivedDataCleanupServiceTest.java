package com.litetask.infra.application.deriveddata;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.infra.domain.exportjob.ExportJobEntity;
import com.litetask.infra.domain.exportjob.ExportJobStatus;
import com.litetask.infra.infrastructure.mapper.ExportJobMapper;
import com.litetask.infra.infrastructure.mapper.NotificationMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link DerivedDataCleanupService}: a {@code *.purged} event deletes scoped
 * notifications, cancels QUEUED/RUNNING export jobs, and enqueues S3-cleanup for completed export
 * objects. {@code issue.purged} touches only notifications (exports are project-scoped).
 */
class DerivedDataCleanupServiceTest {

    private NotificationMapper notificationMapper;
    private ExportJobMapper exportJobMapper;
    private ObjectCleanupMapper objectCleanupMapper;
    private RetentionClock retentionClock;
    private DerivedDataCleanupService service;

    private static final Instant NOW = Instant.parse("2026-02-20T03:17:00Z");
    private static final LocalDateTime NOW_LOCAL = LocalDateTime.parse("2026-02-20T03:17:00");

    @BeforeEach
    void setUp() {
        notificationMapper = mock(NotificationMapper.class);
        exportJobMapper = mock(ExportJobMapper.class);
        objectCleanupMapper = mock(ObjectCleanupMapper.class);
        retentionClock = mock(RetentionClock.class);
        when(retentionClock.now()).thenReturn(NOW);
        when(retentionClock.nowLocal()).thenReturn(NOW_LOCAL);
        service = new DerivedDataCleanupService(notificationMapper, exportJobMapper, objectCleanupMapper, retentionClock);
    }

    @Test
    void workspacePurged_deletesNotificationsCancelsExportsEnqueuesObjects() {
        UUID workspaceId = UUID.randomUUID();
        ExportJobEntity completed = completedExport();
        when(exportJobMapper.selectSuccessByWorkspace(workspaceId)).thenReturn(List.of(completed));

        service.cleanupPurged("workspace.purged", workspaceId);

        verify(notificationMapper).deleteByWorkspace(workspaceId);
        verify(exportJobMapper).cancelByWorkspace(eq(workspaceId), eq("resource purged"), eq(NOW_LOCAL));
        verify(objectCleanupMapper).insertIgnoreOnConflict(any(), eq(completed.getFileId()),
                eq(completed.getBucket()), eq(completed.getObjectKey()), eq("export_purged"), eq(NOW));
    }

    @Test
    void projectPurged_deletesNotificationsCancelsExportsEnqueuesObjects() {
        UUID projectId = UUID.randomUUID();
        when(exportJobMapper.selectSuccessByProject(projectId)).thenReturn(List.of());

        service.cleanupPurged("project.purged", projectId);

        verify(notificationMapper).deleteByProject(projectId);
        verify(exportJobMapper).cancelByProject(eq(projectId), eq("resource purged"), eq(NOW_LOCAL));
        verifyNoInteractions(objectCleanupMapper); // no completed exports -> no enqueue
    }

    @Test
    void issuePurged_deletesNotificationsOnly_noExportCleanup() {
        UUID issueId = UUID.randomUUID();
        service.cleanupPurged("issue.purged", issueId);
        verify(notificationMapper).deleteByIssueTarget(issueId);
        verifyNoInteractions(exportJobMapper, objectCleanupMapper);
    }

    @Test
    void unsupportedEventType_isIgnored() {
        service.cleanupPurged("comment.purged", UUID.randomUUID());
        verifyNoInteractions(notificationMapper, exportJobMapper, objectCleanupMapper);
    }

    private ExportJobEntity completedExport() {
        ExportJobEntity job = new ExportJobEntity();
        job.setId(UUID.randomUUID());
        job.setFileId(UUID.randomUUID());
        job.setBucket("litetask-exports");
        job.setObjectKey("exports/ws/issue_export.xlsx");
        job.setStatus(ExportJobStatus.SUCCESS.name());
        return job;
    }
}
