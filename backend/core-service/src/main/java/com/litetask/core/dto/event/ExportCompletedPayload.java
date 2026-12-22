package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Payload of {@code export.issues.completed}, published by core-service after the file is uploaded
 * to the exports bucket. infra-service consumes it to flip {@code export_jobs} to SUCCESS and record
 * the object location used by the download endpoint.
 *
 * @param exportJobId  id of the export job
 * @param workspaceId  id of the workspace being exported
 * @param projectId    id of the project being exported
 * @param requesterId  id of the user who requested the export
 * @param fileId       generated id identifying the uploaded file
 * @param bucket       object-store bucket the file was uploaded to
 * @param objectKey    object key of the uploaded file within the bucket
 * @param filename     display filename used by the download endpoint
 * @param contentType  MIME type of the uploaded file
 * @param sizeBytes    size of the uploaded file in bytes
 * @param totalRows    number of rows exported
 */
public record ExportCompletedPayload(
        UUID exportJobId,
        UUID workspaceId,
        UUID projectId,
        UUID requesterId,
        UUID fileId,
        String bucket,
        String objectKey,
        String filename,
        String contentType,
        long sizeBytes,
        long totalRows
) implements ExportTerminationEvent {}
