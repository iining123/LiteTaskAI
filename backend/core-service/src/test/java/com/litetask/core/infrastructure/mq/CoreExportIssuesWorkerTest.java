package com.litetask.core.infrastructure.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.MqConstants;
import com.litetask.core.application.consumed.CoreConsumedEventService;
import com.litetask.core.application.issue.export.CoreExportIssuesApplicationService;
import com.litetask.core.dto.event.ExportRequestedPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CoreExportIssuesWorkerTest {

    @Mock ObjectMapper objectMapper;
    @Mock CoreExportIssuesApplicationService exportService;
    @Mock CoreConsumedEventService consumedEventService;

    @InjectMocks CoreExportIssuesWorker worker;

    private final UUID eventId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID requesterId = UUID.randomUUID();

    @Test
    void handleProcessesExportAndRecordsStartedAndCompleted() throws Exception {
        // Setup payload and envelope
        EventEnvelope<JsonNode> envelope = new EventEnvelope<>(eventId, MqConstants.EXPORT_ISSUES_REQUESTED, LocalDateTime.now(), null);
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        Message message = new Message(body, new MessageProperties());

        ExportRequestedPayload req = new ExportRequestedPayload(jobId, workspaceId, projectId, requesterId, "CSV", null);

        // Mock parse Envelope
        when(objectMapper.readValue(eq(body), any(com.fasterxml.jackson.core.type.TypeReference.class))).thenReturn(envelope);
        when(objectMapper.treeToValue(any(), eq(ExportRequestedPayload.class))).thenReturn(req);

        // Mock claim
        when(consumedEventService.claim(eventId, CoreExportMqConfig.EXPORT_CONSUMER, "export.issues.requested")).thenReturn(true);

        // Mock export service
        CoreExportIssuesApplicationService.UploadedFile file = new CoreExportIssuesApplicationService.UploadedFile(
                "bucket", "key", "file.csv", CoreExportIssuesApplicationService.ExportFormat.CSV, 100L, 10L);
        when(exportService.processExport(eventId, req)).thenReturn(file);

        // Run
        worker.handle(message);

        // Verify claim is called
        verify(consumedEventService).claim(eventId, CoreExportMqConfig.EXPORT_CONSUMER, "export.issues.requested");

        // Verify started and completed are called
        verify(exportService).recordStarted(req);
        verify(exportService).recordCompleted(req, file);
    }
}
