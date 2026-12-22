package com.litetask.infra.dto.exportjob;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Issue filter snapshot for an export request. Field names mirror core-service's
 * {@code ExportFilters} so the serialised {@code export.issues.requested} payload deserialises
 * cleanly on the consumer side.
 */
@Schema(description = "ExportFilters")
public record ExportFilters(
        /** Filter by issue state ID. */
        UUID stateId,
        /** Filter by assignee user ID. */
        UUID assigneeId,
        /** Filter by label ID. */
        UUID labelId,
        /** Filter by priority. */
        String priority,
        /** Free-text keyword filter. */
        String keyword
) {
    public static ExportFilters empty() {
        return new ExportFilters(null, null, null, null, null);
    }
}
