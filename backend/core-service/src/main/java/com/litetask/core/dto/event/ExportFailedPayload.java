package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Payload of {@code export.issues.failed}, published by core-service when generation or upload fails
 * (e.g. the requester lacks project access, or the object store is unreachable). infra-service
 * consumes it to flip {@code export_jobs} to FAILED with the recorded {@code errorMessage}.
 *
 * @param exportJobId  id of the export job
 * @param workspaceId  id of the workspace being exported
 * @param projectId    id of the project being exported
 * @param requesterId  id of the user who requested the export
 * @param errorMessage recorded reason for the failure
 */
public record ExportFailedPayload(
        UUID exportJobId,
        UUID workspaceId,
        UUID projectId,
        UUID requesterId,
        String errorMessage
) implements ExportTerminationEvent {}
