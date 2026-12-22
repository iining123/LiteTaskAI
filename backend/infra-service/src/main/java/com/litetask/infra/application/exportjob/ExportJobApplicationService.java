package com.litetask.infra.application.exportjob;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.security.UserContextHolder;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.exportjob.ExportJobEntity;
import com.litetask.infra.domain.exportjob.ExportJobStatus;
import com.litetask.infra.domain.permission.CorePermissionClient;
import com.litetask.infra.dto.exportjob.CreateIssuesExportRequest;
import com.litetask.infra.dto.exportjob.ExportCompletedEventPayload;
import com.litetask.infra.dto.exportjob.ExportFailedEventPayload;
import com.litetask.infra.dto.exportjob.ExportStartedEventPayload;
import com.litetask.infra.dto.exportjob.ExportJobResponse;
import com.litetask.infra.dto.exportjob.ExportRequestedEventPayload;
import com.litetask.infra.infrastructure.mapper.ExportJobMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * infra-side export job lifecycle: create (insert + publish request), status query, download, and
 * the completion/failure consumers that flip the job's terminal state.
 *
 * <p>infra never queries issue data — it records the job, asks core-service to generate the file via
 * {@code export.issues.requested}, and records the object location core reports back. The download
 * endpoint streams directly from the exports bucket using that location.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExportJobApplicationService {

    /** Consumer name recorded in the consumed ledger for {@code export.issues.*} events. */
    public static final String EXPORT_RESULT_CONSUMER = "infra-export";

    private final ExportJobMapper exportJobMapper;
    private final ExportJobEventPublisher eventPublisher;
    private final CorePermissionClient permissionClient;
    private final ObjectStorageService objectStorageService;
    private final ObjectMapper objectMapper;
    private final com.litetask.infra.application.consumed.ConsumedEventService consumedEventService;

    /**
     * Creates an export job in QUEUED and publishes {@code export.issues.requested} in the same
     * transaction. Returns immediately — the file is generated asynchronously by core-service.
     */
    @Transactional
    public ExportJobResponse createIssuesExport(CreateIssuesExportRequest request) {
        UUID requesterId = UserContextHolder.get().getUserId();

        // Best-effort membership check; core-service re-checks authoritatively before generating.
        if (!permissionClient.isProjectMember(request.projectId(), requesterId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not a member of this project");
        }

        ExportJobEntity job = new ExportJobEntity();
        UUID jobId = UUID.randomUUID();
        job.setId(jobId);
        job.setWorkspaceId(request.workspaceId());
        job.setProjectId(request.projectId());
        job.setRequesterId(requesterId);
        job.setExportType("ISSUES");
        job.setFormat(request.safeFormat());
        job.setFiltersJson(serializeFilters(request.safeFilters()));
        job.setStatus(ExportJobStatus.QUEUED.name());
        job.setProgress(0);
        job.setExportedRows(0L);
        exportJobMapper.insert(job);

        ExportRequestedEventPayload payload = new ExportRequestedEventPayload(
                jobId, request.workspaceId(), request.projectId(), requesterId,
                request.safeFormat(), request.safeFilters());
        eventPublisher.publishExportRequested(payload);

        log.info("Created export job {} for project {} format {}", jobId, request.projectId(), request.safeFormat());
        return ExportJobResponse.of(job);
    }

    /**
     * Returns the export job for {@code exportJobId}, scoped to the current user as its requester.
     *
     * @param exportJobId id of the export job to load
     * @return the requester's export job
     * @throws BizException {@link InfraErrorCode#EXPORT_NOT_FOUND} if no such job exists, or
     *         {@link InfraErrorCode#FORBIDDEN} if the current user is not its requester
     */
    @Transactional(readOnly = true)
    public ExportJobResponse getExportJob(UUID exportJobId) {
        ExportJobEntity job = requireOwnedJob(exportJobId);
        return ExportJobResponse.of(job);
    }

    /**
     * Streams the completed export's object directly from the exports bucket.
     *
     * @param exportJobId id of the export job to download
     * @return the object stream plus filename/content-type/size for response headers; the caller is
     *         responsible for closing the stream
     * @throws BizException {@link InfraErrorCode#EXPORT_NOT_FOUND} or {@link InfraErrorCode#FORBIDDEN}
     *         from the ownership check, or {@link InfraErrorCode#EXPORT_NOT_READY} if the job is not
     *         SUCCESS yet or has no stored object
     */
    @Transactional(readOnly = true)
    public ExportDownloadResult downloadExport(UUID exportJobId) {
        ExportJobEntity job = requireOwnedJob(exportJobId);
        if (!ExportJobStatus.SUCCESS.name().equals(job.getStatus()) || job.getObjectKey() == null) {
            throw new BizException(InfraErrorCode.EXPORT_NOT_READY);
        }
        InputStream stream = objectStorageService.getObject(job.getBucket(), job.getObjectKey());
        long size = job.getSizeBytes() == null ? -1L : job.getSizeBytes();
        return new ExportDownloadResult(
                stream, job.getFilename(), guessContentType(job.getFilename()), size);
    }

    // --- MQ consumers ---

    /**
     * Applies an {@code export.issues.started} event, flipping a QUEUED job to RUNNING. An unknown
     * job is ignored without recording the event; a job already past QUEUED is acknowledged as
     * consumed but left unchanged. Idempotent via the consumed-event ledger.
     */
    @Transactional
    public void consumeStarted(UUID eventId, ExportStartedEventPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, EXPORT_RESULT_CONSUMER)) {
            log.info("Skipping duplicate export.issues.started eventId={}", eventId);
            return;
        }
        ExportJobEntity job = exportJobMapper.selectById(payload.exportJobId());
        if (job == null) {
            log.warn("export.issues.started for unknown job {} — ignoring", payload.exportJobId());
            return;
        }
        if (!ExportJobStatus.QUEUED.name().equals(job.getStatus())) {
            log.info("Export job {} already past QUEUED (current: {}) — ignoring started event", job.getId(), job.getStatus());
            consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.started");
            return;
        }
        job.setStatus(ExportJobStatus.RUNNING.name());
        exportJobMapper.updateById(job);
        consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.started");
        log.info("Export job {} -> RUNNING", job.getId());
    }

    /**
     * Applies an {@code export.issues.completed} event, marking a QUEUED/RUNNING job SUCCESS and
     * recording the object location core-service reports back. A job already in a terminal state is
     * acknowledged as consumed but not regressed. Idempotent via the consumed-event ledger.
     */
    @Transactional
    public void consumeCompleted(UUID eventId, ExportCompletedEventPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, EXPORT_RESULT_CONSUMER)) {
            log.info("Skipping duplicate export.issues.completed eventId={}", eventId);
            return;
        }
        ExportJobEntity job = exportJobMapper.selectById(payload.exportJobId());
        if (job == null) {
            log.warn("export.issues.completed for unknown job {} — ignoring", payload.exportJobId());
            return;
        }
        // A late failed (or an earlier success) must not regress a terminal SUCCESS/FAILED.
        if (!ExportJobStatus.QUEUED.name().equals(job.getStatus()) && !ExportJobStatus.RUNNING.name().equals(job.getStatus())) {
            log.info("Export job {} already in terminal state {} — ignoring completion", job.getId(), job.getStatus());
            consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.completed");
            return;
        }
        job.setStatus(ExportJobStatus.SUCCESS.name());
        job.setFileId(payload.fileId());
        job.setBucket(payload.bucket());
        job.setObjectKey(payload.objectKey());
        job.setFilename(payload.filename());
        job.setSizeBytes(payload.sizeBytes());
        job.setTotalRows(payload.totalRows());
        job.setExportedRows(payload.totalRows());
        job.setProgress(100);
        job.setFinishedAt(LocalDateTime.now());
        job.setErrorMessage(null);
        exportJobMapper.updateById(job);
        consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.completed");
        log.info("Export job {} -> SUCCESS ({} rows, {}/{})",
                job.getId(), payload.totalRows(), payload.bucket(), payload.objectKey());
    }

    /**
     * Applies an {@code export.issues.failed} event, marking a QUEUED/RUNNING job FAILED with the
     * reported error message. A job already in a terminal state is acknowledged as consumed but not
     * regressed. Idempotent via the consumed-event ledger.
     */
    @Transactional
    public void consumeFailed(UUID eventId, ExportFailedEventPayload payload) {
        if (consumedEventService.alreadyConsumed(eventId, EXPORT_RESULT_CONSUMER)) {
            log.info("Skipping duplicate export.issues.failed eventId={}", eventId);
            return;
        }
        ExportJobEntity job = exportJobMapper.selectById(payload.exportJobId());
        if (job == null) {
            log.warn("export.issues.failed for unknown job {} — ignoring", payload.exportJobId());
            return;
        }
        // Do not regress an already-SUCCESS/FAILED job.
        if (!ExportJobStatus.QUEUED.name().equals(job.getStatus()) && !ExportJobStatus.RUNNING.name().equals(job.getStatus())) {
            log.info("Export job {} already in terminal state {} — ignoring late failure", job.getId(), job.getStatus());
            consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.failed");
            return;
        }
        job.setStatus(ExportJobStatus.FAILED.name());
        job.setErrorMessage(payload.errorMessage());
        job.setFinishedAt(LocalDateTime.now());
        exportJobMapper.updateById(job);
        consumedEventService.markConsumed(eventId, EXPORT_RESULT_CONSUMER, "export.issues.failed");
        log.warn("Export job {} -> FAILED: {}", job.getId(), payload.errorMessage());
    }

    // --- helpers ---

    /** Loads a job and enforces that the caller is its requester. */
    private ExportJobEntity requireOwnedJob(UUID exportJobId) {
        ExportJobEntity job = exportJobMapper.selectById(exportJobId);
        if (job == null) {
            throw new BizException(InfraErrorCode.EXPORT_NOT_FOUND);
        }
        UUID currentUserId = UserContextHolder.get().getUserId();
        if (!job.getRequesterId().equals(currentUserId)) {
            throw new BizException(InfraErrorCode.FORBIDDEN, "Not allowed to access this export");
        }
        return job;
    }

    private String serializeFilters(com.litetask.infra.dto.exportjob.ExportFilters filters) {
        try {
            return objectMapper.writeValueAsString(filters);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialise export filters, storing empty", e);
            return null;
        }
    }

    private static String guessContentType(String filename) {
        if (filename == null) {
            return "application/octet-stream";
        }
        return filename.toLowerCase().endsWith(".xlsx")
                ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                : "text/csv";
    }
}
