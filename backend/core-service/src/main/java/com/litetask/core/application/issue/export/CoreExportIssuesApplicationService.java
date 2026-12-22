package com.litetask.core.application.issue.export;

import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.permission.PermissionService;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.dto.event.ExportCompletedPayload;
import com.litetask.core.dto.event.ExportFailedPayload;
import com.litetask.core.dto.event.ExportRequestedPayload;
import com.litetask.core.dto.event.ExportStartedPayload;
import com.litetask.common.mq.MqConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * core-side orchestration of an issue export.
 *
 * <p>Flow:
 * <ol>
 *   <li>authoritatively re-check that the {@code requesterId} is a project member (infra only does a
 *       best-effort check — core owns the membership data);</li>
 *   <li>resolve the project identifier for the human-readable issue key;</li>
 *   <li>stream the issues to a temp file via keyset pagination + a streaming CSV/SXSSF writer — the
 *       full result set is never held in memory;</li>
 *   <li>upload the temp file to the {@code exports} bucket;</li>
 *   <li>publish {@code export.issues.completed} through the outbox (transactional with the
 *       idempotency claim) so the completion is durable even if MQ is momentarily down.</li>
 * </ol>
 * Any failure surfaces as {@code export.issues.failed} (see {@code CoreExportIssuesWorker}).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CoreExportIssuesApplicationService {

    private static final int BATCH_SIZE = 500;

    private final PermissionService permissionService;
    private final ExportIssueQueryService queryService;
    private final ObjectStorageService objectStorageService;
    private final StorageProperties storageProperties;
    private final OutboxEventPublisher outboxEventPublisher;

    /**
     * Generates the file and uploads it, returning the object location. Throws on any failure so the
     * worker can publish a failed event. Heavy I/O runs outside any DB transaction; the caller (the
     * MQ worker, a separate bean) invokes {@link #recordCompleted} / {@link #recordFailed} afterwards
     * so their {@code @Transactional} boundaries take effect (self-invocation would bypass the proxy
     * and leave {@link OutboxEventPublisher#publishEvent} — which is {@code MANDATORY} — without a
     * transaction).
     */
    public UploadedFile processExport(UUID eventId, ExportRequestedPayload req) {
        // 1. Authoritative permission check — core owns the membership truth.
        permissionService.requireProjectMember(req.projectId(), req.requesterId());

        ProjectEntity project = queryService.getProject(req.projectId());
        if (project == null) {
            throw new IllegalArgumentException("Project not found: " + req.projectId());
        }
        String identifier = project.getIdentifier() == null ? "" : project.getIdentifier();

        ExportFormat format = ExportFormat.fromCode(req.safeFormat());
        GeneratedFile generated = generate(req, identifier, format);
        return upload(req, generated);
    }

    private GeneratedFile generate(ExportRequestedPayload req, String identifier, ExportFormat format) {
        Path temp = null;
        try {
            temp = Files.createTempFile("litetask-export-", format.extension());
            try (OutputStream fos = new BufferedOutputStream(Files.newOutputStream(temp));
                 IssueExportWriter writer = format.writer(fos, identifier)) {
                writer.writeHeader();
                UUID lastId = null;
                long total = 0;
                while (true) {
                    ExportIssueQueryService.IssueBatch batch =
                            queryService.fetchNextBatch(req.projectId(), req.filters(), lastId, BATCH_SIZE);
                    if (batch.rows().isEmpty()) {
                        break;
                    }
                    writer.writeRows(batch.rows());
                    total += batch.rows().size();
                    lastId = batch.nextLastId();
                }
                log.info("Export job {} generated {} rows to temp file", req.exportJobId(), total);
                return new GeneratedFile(temp, format, total);
            }
        } catch (Exception e) {
            deleteQuietly(temp);
            throw new ExportGenerationException("Failed to generate export for job " + req.exportJobId(), e);
        }
    }

    private UploadedFile upload(ExportRequestedPayload req, GeneratedFile generated) {
        String bucket = storageProperties.resolveBucket("exports");
        String filename = "issues_" + shortId(req.exportJobId()) + generated.format().extension();
        String objectKey = "exports/" + req.workspaceId() + "/" + req.exportJobId() + "/" + filename;
        long size;
        try {
            size = Files.size(generated.tempPath());
        } catch (IOException e) {
            deleteQuietly(generated.tempPath());
            throw new ExportGenerationException("Could not stat export temp file", e);
        }
        try (FileInputStream in = new FileInputStream(generated.tempPath().toFile())) {
            objectStorageService.putObject(bucket, objectKey, in, size, generated.format().contentType());
            log.info("Export job {} uploaded {} bytes to {}/{}", req.exportJobId(), size, bucket, objectKey);
            return new UploadedFile(bucket, objectKey, filename, generated.format(), size, generated.totalRows());
        } catch (Exception e) {
            throw new ExportGenerationException("Failed to upload export for job " + req.exportJobId(), e);
        } finally {
            deleteQuietly(generated.tempPath());
        }
    }

    /**
     * Publishes a started event through the outbox.
     */
    @Transactional
    public void recordStarted(ExportRequestedPayload req) {
        ExportStartedPayload payload = new ExportStartedPayload(req.exportJobId());
        outboxEventPublisher.publishEvent(MqConstants.EXPORT_ISSUES_STARTED, payload);
    }

    /**
     * Writes the completion event to the outbox.
     */
    @Transactional
    public void recordCompleted(ExportRequestedPayload req, UploadedFile file) {
        ExportCompletedPayload payload = new ExportCompletedPayload(
                req.exportJobId(), req.workspaceId(), req.projectId(), req.requesterId(),
                UUID.randomUUID(), file.bucket(), file.objectKey(), file.filename(),
                file.format().contentType(), file.sizeBytes(), file.totalRows());
        outboxEventPublisher.publishEvent(MqConstants.EXPORT_ISSUES_COMPLETED, payload);
    }

    /** Publishes a failed event through the outbox. Does NOT claim the event (allows MQ redelivery). */
    @Transactional
    public void recordFailed(ExportRequestedPayload req, String errorMessage) {
        String safe = errorMessage == null ? "export failed" :
                (errorMessage.length() > 1000 ? errorMessage.substring(0, 1000) : errorMessage);
        ExportFailedPayload payload = new ExportFailedPayload(
                req.exportJobId(), req.workspaceId(), req.projectId(), req.requesterId(), safe);
        outboxEventPublisher.publishEvent(MqConstants.EXPORT_ISSUES_FAILED, payload);
    }

    private static String shortId(UUID id) {
        return id.toString().replace("-", "").substring(0, 8);
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
                // best-effort cleanup of the temp spill file
            }
        }
    }

    /** Supported export formats. */
    public enum ExportFormat {
        CSV(".csv", "text/csv"),
        XLSX(".xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

        private final String extension;
        private final String contentType;

        ExportFormat(String extension, String contentType) {
            this.extension = extension;
            this.contentType = contentType;
        }

        public String extension() { return extension; }
        public String contentType() { return contentType; }

        /**
         * Creates a writer that emits rows in this format to {@code out}, prefixing each issue key
         * with the project {@code identifier}.
         */
        public IssueExportWriter writer(OutputStream out, String identifier) {
            return switch (this) {
                case CSV -> new IssueCsvWriter(out, identifier);
                case XLSX -> new IssueXlsxWriter(out, identifier);
            };
        }

        /**
         * Maps a case-insensitive format code to an {@link ExportFormat}; anything other than
         * "XLSX" defaults to CSV.
         */
        public static ExportFormat fromCode(String code) {
            if (code != null && code.equalsIgnoreCase("XLSX")) {
                return XLSX;
            }
            return CSV;
        }
    }

    /** Carrier for the generated temp file before upload. */
    private record GeneratedFile(Path tempPath, ExportFormat format, long totalRows) {}

    /** Carrier for the uploaded object location. */
    public record UploadedFile(String bucket, String objectKey, String filename,
                               ExportFormat format, long sizeBytes, long totalRows) {}

    /** Unchecked carrier so generation/upload failures propagate to the worker uniformly. */
    public static class ExportGenerationException extends RuntimeException {
        public ExportGenerationException(String message, Throwable cause) { super(message, cause); }
    }
}
