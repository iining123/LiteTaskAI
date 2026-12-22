package com.litetask.core.dto.event;

import java.util.UUID;

/**
 * Issue filter snapshot captured at export-request time. Mirrors the list/query filters supported by
 * {@code IssueQueryService} so the exported rows match what the user would see in the UI. Carried
 * inside {@link ExportRequestedPayload} so core-service can apply it during streaming generation
 * without any cross-service lookup.
 *
 * @param stateId    optional state filter
 * @param assigneeId optional assignee filter
 * @param labelId    optional label filter
 * @param priority   optional priority filter
 * @param keyword    optional title/description keyword
 */
public record ExportFilters(
        UUID stateId,
        UUID assigneeId,
        UUID labelId,
        String priority,
        String keyword
) {
    public static ExportFilters empty() {
        return new ExportFilters(null, null, null, null, null);
    }
}
