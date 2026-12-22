package com.litetask.infra.application.objectcleanup;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.mq.MqConstants;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.domain.file.FileAssetEntity;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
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
 * Unit tests for {@link ObjectCleanupEnqueueService}: a {@code *.purged} event soft-deletes the
 * bindings/documents/assets under the purged parent and enqueues one cleanup task per asset; an
 * already-consumed event is skipped (no soft-delete, no enqueue).
 */
class ObjectCleanupEnqueueServiceTest {

    private FileAssetMapper fileAssetMapper;
    private FileBindingMapper fileBindingMapper;
    private ProjectDocumentMapper projectDocumentMapper;
    private ObjectCleanupMapper objectCleanupMapper;
    private ConsumedEventService consumedEventService;
    private RetentionClock retentionClock;
    private ObjectCleanupEnqueueService service;

    private static final Instant NOW = Instant.parse("2026-02-20T03:17:00Z");
    private static final LocalDateTime NOW_LOCAL = LocalDateTime.parse("2026-02-20T03:17:00");

    @BeforeEach
    void setUp() {
        fileAssetMapper = mock(FileAssetMapper.class);
        fileBindingMapper = mock(FileBindingMapper.class);
        projectDocumentMapper = mock(ProjectDocumentMapper.class);
        objectCleanupMapper = mock(ObjectCleanupMapper.class);
        consumedEventService = mock(ConsumedEventService.class);
        retentionClock = mock(RetentionClock.class);
        when(retentionClock.now()).thenReturn(NOW);
        when(retentionClock.nowLocal()).thenReturn(NOW_LOCAL);

        service = new ObjectCleanupEnqueueService(fileAssetMapper, fileBindingMapper, projectDocumentMapper,
                objectCleanupMapper, consumedEventService, retentionClock);
    }

    @Test
    void workspacePurged_softDeletesAndEnqueuesPerAsset() {
        UUID eventId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(MqConstants.INFRA_OBJECT_PURGE_CONSUMER), eq("workspace.purged")))
                .thenReturn(true);
        FileAssetEntity a1 = asset("bucket-a", "key-a");
        FileAssetEntity a2 = asset("bucket-b", "key-b");
        when(fileAssetMapper.selectAllByWorkspace(workspaceId)).thenReturn(List.of(a1, a2));
        when(objectCleanupMapper.insertIgnoreOnConflict(any(), any(), any(), any(), any(), any())).thenReturn(1);

        service.processPurgeEvent(eventId, "workspace.purged", workspaceId);

        verify(fileBindingMapper).softDeleteAllByWorkspace(eq(workspaceId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(projectDocumentMapper).softDeleteAllByWorkspace(eq(workspaceId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(fileAssetMapper).softDeleteAllByWorkspace(eq(workspaceId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(objectCleanupMapper).insertIgnoreOnConflict(any(), eq(a1.getId()), eq("bucket-a"), eq("key-a"), eq("workspace_purged"), eq(NOW));
        verify(objectCleanupMapper).insertIgnoreOnConflict(any(), eq(a2.getId()), eq("bucket-b"), eq("key-b"), eq("workspace_purged"), eq(NOW));
    }

    @Test
    void projectPurged_softDeletesAndEnqueuesPerAsset() {
        UUID eventId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId), eq(MqConstants.INFRA_OBJECT_PURGE_CONSUMER), eq("project.purged")))
                .thenReturn(true);
        when(fileAssetMapper.selectAllByProject(projectId)).thenReturn(List.of(asset("bucket", "key")));
        when(objectCleanupMapper.insertIgnoreOnConflict(any(), any(), any(), any(), any(), any())).thenReturn(1);

        service.processPurgeEvent(eventId, "project.purged", projectId);

        verify(fileBindingMapper).softDeleteAllByProject(eq(projectId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(projectDocumentMapper).softDeleteAllByProject(eq(projectId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(fileAssetMapper).softDeleteAllByProject(eq(projectId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(objectCleanupMapper).insertIgnoreOnConflict(any(), any(), eq("bucket"), eq("key"), eq("project_purged"), eq(NOW));
    }

    @Test
    void issuePurged_softDeletesAttachmentsAndEnqueues() {
        UUID eventId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        FileAssetEntity asset = asset("bucket", "key");
        when(consumedEventService.claim(eq(eventId), eq(MqConstants.INFRA_OBJECT_PURGE_CONSUMER), eq("issue.purged")))
                .thenReturn(true);
        when(fileAssetMapper.selectIssueAttachmentAssetsByTarget(issueId)).thenReturn(List.of(asset));
        when(objectCleanupMapper.insertIgnoreOnConflict(any(), any(), any(), any(), any(), any())).thenReturn(1);

        service.processPurgeEvent(eventId, "issue.purged", issueId);

        verify(fileBindingMapper).softDeleteIssueAttachmentsByTarget(eq(issueId), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(fileAssetMapper).softDeleteAllByIds(eq(List.of(asset.getId())), eq(NOW), eq(NOW), eq(NOW_LOCAL));
        verify(objectCleanupMapper).insertIgnoreOnConflict(any(), eq(asset.getId()), eq("bucket"), eq("key"), eq("issue_purged"), eq(NOW));
    }

    @Test
    void alreadyConsumed_skipsSoftDeleteAndEnqueue() {
        UUID eventId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        when(consumedEventService.claim(any(), any(), any())).thenReturn(false);

        service.processPurgeEvent(eventId, "workspace.purged", workspaceId);

        verifyNoInteractions(fileAssetMapper, fileBindingMapper, projectDocumentMapper, objectCleanupMapper);
    }

    @Test
    void noAssetsUnderWorkspace_skipsSoftDeleteAndEnqueue() {
        UUID eventId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        when(consumedEventService.claim(any(), any(), any())).thenReturn(true);
        when(fileAssetMapper.selectAllByWorkspace(workspaceId)).thenReturn(List.of());

        service.processPurgeEvent(eventId, "workspace.purged", workspaceId);

        verifyNoInteractions(fileBindingMapper, projectDocumentMapper, objectCleanupMapper);
        verify(fileAssetMapper, never()).softDeleteAllByWorkspace(any(), any(), any(), any());
    }

    @Test
    void unsupportedEventType_claimsButDoesNothing() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.claim(any(), any(), any())).thenReturn(true);

        service.processPurgeEvent(eventId, "comment.purged", UUID.randomUUID());

        verifyNoInteractions(fileAssetMapper, fileBindingMapper, projectDocumentMapper, objectCleanupMapper);
    }

    private FileAssetEntity asset(String bucket, String objectKey) {
        FileAssetEntity a = new FileAssetEntity();
        a.setId(UUID.randomUUID());
        a.setBucket(bucket);
        a.setObjectKey(objectKey);
        return a;
    }
}
