package com.litetask.core.application.issue.export;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.exception.CoreErrorCode;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.dto.event.ExportCompletedPayload;
import com.litetask.core.dto.event.ExportFailedPayload;
import com.litetask.core.dto.event.ExportFilters;
import com.litetask.core.dto.event.ExportRequestedPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class CoreExportIssuesApplicationServiceTest {

    @Mock PermissionService permissionService;
    @Mock ExportIssueQueryService queryService;
    @Mock ObjectStorageService objectStorageService;
    @Mock StorageProperties storageProperties;
    @Mock OutboxEventPublisher outboxEventPublisher;

    @InjectMocks CoreExportIssuesApplicationService service;

    private final UUID jobId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID requesterId = UUID.randomUUID();
    private final UUID eventId = UUID.randomUUID();

    private ExportRequestedPayload request(String format) {
        return new ExportRequestedPayload(jobId, workspaceId, projectId, requesterId, format, ExportFilters.empty());
    }

    @BeforeEach
    void allowUploadAndBucket() {
        lenient().when(storageProperties.resolveBucket("exports")).thenReturn("litetask-exports");
    }

    private void stubOneBatch() {
        ExportIssueRow row = new ExportIssueRow(1, "T", "d", "DONE", "HIGH",
                "Adam", "bug", null, null, "Adam", null, null);
        ExportIssueQueryService.IssueBatch batch = new ExportIssueQueryService.IssueBatch(List.of(row), UUID.randomUUID());
        lenient().when(queryService.fetchNextBatch(eq(projectId), any(), any(), anyInt()))
                .thenReturn(batch)
                .thenReturn(ExportIssueQueryService.IssueBatch.empty());
    }

    private ProjectEntity project() {
        ProjectEntity p = new ProjectEntity();
        p.setId(projectId);
        p.setIdentifier("LTS");
        p.setDeleted(false);
        return p;
    }

    @Test
    void processExportGeneratesUploadsAndRecordsCompleted() {
        when(queryService.getProject(projectId)).thenReturn(project());
        stubOneBatch();

        CoreExportIssuesApplicationService.UploadedFile file = service.processExport(eventId, request("CSV"));

        assertThat(file.format()).isEqualTo(CoreExportIssuesApplicationService.ExportFormat.CSV);
        assertThat(file.bucket()).isEqualTo("litetask-exports");
        assertThat(file.objectKey()).startsWith("exports/" + workspaceId + "/" + jobId + "/");
        assertThat(file.filename()).endsWith(".csv");
        assertThat(file.totalRows()).isEqualTo(1L);

        verify(objectStorageService).putObject(eq("litetask-exports"), eq(file.objectKey()),
                any(), longThat(v -> v > 0L), eq("text/csv"));

        service.recordCompleted(request("CSV"), file);
        verify(outboxEventPublisher).publishEvent(eq("export.issues.completed"), any(ExportCompletedPayload.class));
    }

    @Test
    void processExportRejectsUnauthorizedRequester() {
        // core must authoritatively re-check the requester's project membership.
        doThrow(new BizException(CoreErrorCode.FORBIDDEN, "Not a project member"))
                .when(permissionService).requireProjectMember(projectId, requesterId);

        assertThatThrownBy(() -> service.processExport(eventId, request("CSV")))
                .isInstanceOf(BizException.class);
        verifyNoInteractions(objectStorageService);
    }

    @Test
    void recordStartedPublishesStartedEvent() {
        service.recordStarted(request("CSV"));
        verify(outboxEventPublisher).publishEvent(eq("export.issues.started"), any());
    }

    @Test
    void recordFailedPublishesFailedEventWithTruncatedMessage() {
        String huge = "x".repeat(2000);
        service.recordFailed(request("CSV"), huge);

        ArgumentCaptor<ExportFailedPayload> captor = ArgumentCaptor.forClass(ExportFailedPayload.class);
        verify(outboxEventPublisher).publishEvent(eq("export.issues.failed"), captor.capture());
        assertThat(captor.getValue().errorMessage()).hasSize(1000);
    }

    @Test
    void processExportXlsxUsesXlsxContentType() {
        when(queryService.getProject(projectId)).thenReturn(project());
        stubOneBatch();

        CoreExportIssuesApplicationService.UploadedFile file = service.processExport(eventId, request("XLSX"));

        assertThat(file.format()).isEqualTo(CoreExportIssuesApplicationService.ExportFormat.XLSX);
        assertThat(file.filename()).endsWith(".xlsx");
        verify(objectStorageService).putObject(eq("litetask-exports"), eq(file.objectKey()),
                any(), longThat(v -> v > 0L), eq("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }
}
