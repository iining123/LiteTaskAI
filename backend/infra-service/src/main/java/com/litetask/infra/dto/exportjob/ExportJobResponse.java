package com.litetask.infra.dto.exportjob;

import io.swagger.v3.oas.annotations.media.Schema;

import com.litetask.infra.domain.exportjob.ExportJobEntity;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Status view of an export job, returned by {@code GET /api/v1/exports/{exportJobId}}.
 * {@code downloadable} is true only once the file has been uploaded (SUCCESS with an object key).
 */
@Schema(description = "ExportJobResponse")
public record ExportJobResponse(
        /** ID of the export job. */
        UUID id,
        /** ID of the workspace the export belongs to. */
        UUID workspaceId,
        /** ID of the project the export belongs to. */
        UUID projectId,
        /** Current status of the export job. */
        String status,
        /** Requested export format. */
        String format,
        /** Type of export performed. */
        String exportType,
        /** Overall progress as a percentage. */
        Integer progress,
        /** Total number of rows to export. */
        Long totalRows,
        /** Number of rows exported so far. */
        Long exportedRows,
        /** Name of the generated file, once available. */
        String filename,
        /** Whether the generated file is ready for download. */
        boolean downloadable,
        /** Error detail, when the job failed. */
        String errorMessage,
        /** Time the job was created. */
        LocalDateTime createdAt,
        /** Time the job started running. */
        LocalDateTime startedAt,
        /** Time the job finished. */
        LocalDateTime finishedAt
) {
    public static ExportJobResponse of(ExportJobEntity e) {
        boolean downloadable = "SUCCESS".equals(e.getStatus()) && e.getObjectKey() != null;
        return new ExportJobResponse(
                e.getId(), e.getWorkspaceId(), e.getProjectId(), e.getStatus(), e.getFormat(),
                e.getExportType(), e.getProgress(), e.getTotalRows(), e.getExportedRows(),
                e.getFilename(), downloadable, e.getErrorMessage(),
                e.getCreatedAt(), e.getStartedAt(), e.getFinishedAt());
    }
}
