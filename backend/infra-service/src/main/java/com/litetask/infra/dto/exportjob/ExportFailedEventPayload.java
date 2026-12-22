package com.litetask.infra.dto.exportjob;

import java.util.UUID;

/**
 * Payload of {@code export.issues.failed}, consumed by infra-service to flip an export job to FAILED.
 * Field names mirror core-service's {@code ExportFailedPayload}.
 */
public record ExportFailedEventPayload(
        /** ID of the failed export job. */
        UUID exportJobId,
        /** ID of the workspace the export belongs to. */
        UUID workspaceId,
        /** ID of the project the export belongs to. */
        UUID projectId,
        /** ID of the user who requested the export. */
        UUID requesterId,
        /** Description of the failure. */
        String errorMessage
) {}
