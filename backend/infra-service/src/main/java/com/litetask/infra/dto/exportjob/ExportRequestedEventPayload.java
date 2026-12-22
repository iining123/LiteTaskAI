package com.litetask.infra.dto.exportjob;

import java.util.UUID;

/**
 * Payload of {@code export.issues.requested}, published by infra-service when a job is created and
 * consumed by core-service. Field names mirror core-service's {@code ExportRequestedPayload}.
 */
public record ExportRequestedEventPayload(
        /** ID of the requested export job. */
        UUID exportJobId,
        /** ID of the workspace to export. */
        UUID workspaceId,
        /** ID of the project to export. */
        UUID projectId,
        /** ID of the user who requested the export. */
        UUID requesterId,
        /** Requested export format. */
        String format,
        /** Snapshot of the issue filters applied at generation time. */
        ExportFilters filters
) {}
