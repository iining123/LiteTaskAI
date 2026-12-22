package com.litetask.infra.dto.exportjob;

import java.util.UUID;

/**
 * Payload of {@code export.issues.started}, published by core-service's
 * {@code CoreExportIssuesApplicationService} once export generation begins and consumed by
 * infra-service's {@code ExportResultConsumer} (via {@code ExportJobApplicationService.consumeStarted})
 * to flip the matching {@code export_jobs} row from QUEUED to RUNNING. Field names mirror
 * core-service's {@code ExportStartedPayload}.
 */
public record ExportStartedEventPayload(
        /** ID of the export job that started. */
        UUID exportJobId
) {}
