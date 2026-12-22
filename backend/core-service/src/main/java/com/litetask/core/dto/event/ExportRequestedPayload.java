package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Payload of {@code export.issues.requested} — published by infra-service when a user creates an
 * export job, consumed by core-service's {@code CoreExportIssuesWorker}.
 *
 * <p>infra only records the job and the request; core owns the issue rows, so it performs the
 * authoritative permission check ({@code requesterId} must be a project member) and the data query.
 *
 * @param exportJobId  id of the export job recorded by infra-service
 * @param workspaceId  id of the workspace being exported
 * @param projectId    id of the project being exported
 * @param requesterId  id of the user who requested the export
 * @param format       requested output format; defaulted to {@code "CSV"} by {@link #safeFormat()}
 * @param filters      issue filter snapshot captured at request time
 */
public record ExportRequestedPayload(
        UUID exportJobId,
        UUID workspaceId,
        UUID projectId,
        UUID requesterId,
        String format,
        ExportFilters filters
) {
    /** Default to CSV when the format is omitted or unrecognised. */
    public String safeFormat() {
        return format == null || format.isBlank() ? "CSV" : format.toUpperCase();
    }
}
