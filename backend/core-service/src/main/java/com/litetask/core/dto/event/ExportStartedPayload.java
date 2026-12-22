package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Payload of {@code export.issues.started}, published by core-service's
 * {@code CoreExportIssuesApplicationService} once export generation begins. infra-service's
 * {@code ExportResultConsumer} consumes it to flip the matching {@code export_jobs} row from QUEUED
 * to RUNNING.
 *
 * @param exportJobId id of the export job
 */
public record ExportStartedPayload(
        UUID exportJobId
) {}
