package com.litetask.infra.dto.exportjob;

import java.util.UUID;

/**
 * Payload of {@code export.issues.completed}, consumed by infra-service to flip an export job to
 * SUCCESS and record the object location used by the download endpoint. Field names mirror
 * core-service's {@code ExportCompletedPayload}.
 */
public record ExportCompletedEventPayload(
        /** ID of the completed export job. */
        UUID exportJobId,
        /** ID of the workspace the export belongs to. */
        UUID workspaceId,
        /** ID of the project the export belongs to. */
        UUID projectId,
        /** ID of the user who requested the export. */
        UUID requesterId,
        /** ID of the generated file asset. */
        UUID fileId,
        /** Storage bucket containing the exported file. */
        String bucket,
        /** Object key of the exported file within the bucket. */
        String objectKey,
        /** Name of the exported file. */
        String filename,
        /** Content type of the exported file. */
        String contentType,
        /** Size of the exported file in bytes. */
        long sizeBytes,
        /** Total number of rows exported. */
        long totalRows
) {}
