package com.litetask.infra.application.exportjob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.exportjob.ExportJobEntity;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.dto.exportjob.CreateIssuesExportRequest;
import com.litetask.infra.dto.exportjob.ExportCompletedEventPayload;
import com.litetask.infra.dto.exportjob.ExportFailedEventPayload;
import com.litetask.infra.dto.exportjob.ExportStartedEventPayload;
import com.litetask.infra.dto.exportjob.ExportFilters;
import com.litetask.infra.dto.exportjob.ExportJobResponse;
import com.litetask.infra.dto.exportjob.ExportRequestedEventPayload;
import com.litetask.infra.infrastructure.mapper.ExportJobMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ExportJobApplicationServiceTest {

    @Mock ExportJobMapper exportJobMapper;
    @Mock ExportJobEventPublisher eventPublisher;
    @Mock CorePermissionClient permissionClient;
    @Mock ObjectStorageService objectStorageService;
    @Mock ConsumedEventService consumedEventService;

    private ExportJobApplicationService service;

    private final UUID requesterId = UUID.randomUUID();
    private final UUID otherUserId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID eventId = UUID.randomUUID();

    @BeforeEach
    void setup() {
        service = new ExportJobApplicationService(exportJobMapper, eventPublisher, permissionClient,
                objectStorageService, new ObjectMapper(), consumedEventService);
        UserContextHolder.set(new CurrentUser(requesterId, "adam@example.com", "Adam"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    private CreateIssuesExportRequest request(String format) {
        return new CreateIssuesExportRequest(workspaceId, projectId, format, ExportFilters.empty());
    }

    @Test
    void createIssuesExportInsertsQueuedJobAndPublishesRequest() {
        when(permissionClient.isProjectMember(projectId, requesterId)).thenReturn(true);
        when(exportJobMapper.insert(any(ExportJobEntity.class))).thenReturn(1);

        ExportJobResponse response = service.createIssuesExport(request("XLSX"));

        assertThat(response.status()).isEqualTo("QUEUED");
        assertThat(response.format()).isEqualTo("XLSX");

        ArgumentCaptor<ExportJobEntity> entityCaptor = ArgumentCaptor.forClass(ExportJobEntity.class);
        verify(exportJobMapper).insert(entityCaptor.capture());
        ExportJobEntity saved = entityCaptor.getValue();
        assertThat(saved.getStatus()).isEqualTo("QUEUED");
        assertThat(saved.getRequesterId()).isEqualTo(requesterId);
        assertThat(saved.getExportType()).isEqualTo("ISSUES");

        ArgumentCaptor<ExportRequestedEventPayload> payloadCaptor =
                ArgumentCaptor.forClass(ExportRequestedEventPayload.class);
        verify(eventPublisher).publishExportRequested(payloadCaptor.capture());
        assertThat(payloadCaptor.getValue().projectId()).isEqualTo(projectId);
        assertThat(payloadCaptor.getValue().format()).isEqualTo("XLSX");
    }

    @Test
    void createIssuesExportRejectsNonMember() {
        when(permissionClient.isProjectMember(projectId, requesterId)).thenReturn(false);
        assertThatThrownBy(() -> service.createIssuesExport(request("CSV")))
                .isInstanceOf(BizException.class);
        verifyNoInteractions(eventPublisher);
        verify(exportJobMapper, never()).insert(any(ExportJobEntity.class));
    }

    @Test
    void consumeStartedMarksJobRunning() {
        ExportJobEntity job = queuedJob();
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        service.consumeStarted(eventId, new ExportStartedEventPayload(job.getId()));

        ArgumentCaptor<ExportJobEntity> captor = ArgumentCaptor.forClass(ExportJobEntity.class);
        verify(exportJobMapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("RUNNING");
    }

    @Test
    void consumeStartedIgnoresIfAlreadyRunning() {
        ExportJobEntity job = queuedJob();
        job.setStatus("RUNNING");
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        service.consumeStarted(eventId, new ExportStartedEventPayload(job.getId()));
        verify(exportJobMapper, never()).updateById(any(ExportJobEntity.class));
    }

    @Test
    void consumeCompletedMarksJobSuccessWithObjectLocation() {
        ExportJobEntity job = queuedJob();
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        ExportCompletedEventPayload payload = new ExportCompletedEventPayload(job.getId(), workspaceId,
                projectId, requesterId, UUID.randomUUID(), "litetask-exports", "exports/w/j/issues_x.csv",
                "issues_x.csv", "text/csv", 2048L, 42L);
        service.consumeCompleted(eventId, payload);

        ArgumentCaptor<ExportJobEntity> captor = ArgumentCaptor.forClass(ExportJobEntity.class);
        verify(exportJobMapper).updateById(captor.capture());
        ExportJobEntity updated = captor.getValue();
        assertThat(updated.getStatus()).isEqualTo("SUCCESS");
        assertThat(updated.getObjectKey()).isEqualTo("exports/w/j/issues_x.csv");
        assertThat(updated.getBucket()).isEqualTo("litetask-exports");
        assertThat(updated.getTotalRows()).isEqualTo(42L);
        assertThat(updated.getSizeBytes()).isEqualTo(2048L);
        assertThat(updated.getFinishedAt()).isNotNull();
    }

    @Test
    void consumeCompletedDoesNotRegressSuccessOnDuplicate() {
        ExportJobEntity job = queuedJob();
        job.setStatus("SUCCESS");
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        service.consumeCompleted(eventId, new ExportCompletedEventPayload(job.getId(), workspaceId,
                projectId, requesterId, UUID.randomUUID(), "b", "k", "f.csv", "text/csv", 1L, 1L));

        verify(exportJobMapper, never()).updateById(any(ExportJobEntity.class));
    }

    @Test
    void consumeCompletedIgnoresIfAlreadyFailed() {
        ExportJobEntity job = queuedJob();
        job.setStatus("FAILED");
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        service.consumeCompleted(eventId, new ExportCompletedEventPayload(job.getId(), workspaceId,
                projectId, requesterId, UUID.randomUUID(), "b", "k", "f.csv", "text/csv", 1L, 1L));

        verify(exportJobMapper, never()).updateById(any(ExportJobEntity.class));
    }

    @Test
    void consumeFailedMarksJobFailedWithMessage() {
        ExportJobEntity job = queuedJob();
        when(consumedEventService.alreadyConsumed(eventId, "infra-export")).thenReturn(false);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);

        service.consumeFailed(eventId, new ExportFailedEventPayload(job.getId(), workspaceId,
                projectId, requesterId, "permission denied"));

        ArgumentCaptor<ExportJobEntity> captor = ArgumentCaptor.forClass(ExportJobEntity.class);
        verify(exportJobMapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("FAILED");
        assertThat(captor.getValue().getErrorMessage()).isEqualTo("permission denied");
    }

    @Test
    void getExportJobDeniesNonRequester() {
        ExportJobEntity job = queuedJob();
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);
        UserContextHolder.set(new CurrentUser(otherUserId, "other@example.com", "Other"));

        assertThatThrownBy(() -> service.getExportJob(job.getId()))
                .isInstanceOf(BizException.class);
    }

    @Test
    void downloadRequiresSuccess() {
        ExportJobEntity job = queuedJob(); // QUEUED, no object key
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);
        assertThatThrownBy(() -> service.downloadExport(job.getId()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining(InfraErrorCode.EXPORT_NOT_READY.getMessage());
    }

    @Test
    void downloadStreamsObjectFromExportsBucket() {
        ExportJobEntity job = queuedJob();
        job.setStatus("SUCCESS");
        job.setBucket("litetask-exports");
        job.setObjectKey("exports/w/j/issues_x.csv");
        job.setFilename("issues_x.csv");
        job.setSizeBytes(123L);
        when(exportJobMapper.selectById(job.getId())).thenReturn(job);
        when(objectStorageService.getObject("litetask-exports", "exports/w/j/issues_x.csv"))
                .thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));

        ExportDownloadResult result = service.downloadExport(job.getId());
        assertThat(result.filename()).isEqualTo("issues_x.csv");
        assertThat(result.contentType()).isEqualTo("text/csv");
        assertThat(result.size()).isEqualTo(123L);
    }

    private ExportJobEntity queuedJob() {
        ExportJobEntity job = new ExportJobEntity();
        UUID jobId = UUID.randomUUID();
        job.setId(jobId);
        job.setWorkspaceId(workspaceId);
        job.setProjectId(projectId);
        job.setRequesterId(requesterId);
        job.setExportType("ISSUES");
        job.setFormat("CSV");
        job.setStatus("QUEUED");
        return job;
    }
}
