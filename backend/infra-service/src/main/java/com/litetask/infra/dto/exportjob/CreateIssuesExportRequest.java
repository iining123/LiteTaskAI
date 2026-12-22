package com.litetask.infra.dto.exportjob;

import io.swagger.v3.oas.annotations.media.Schema;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/**
 * Request body for {@code POST /api/v1/exports/issues}.
 *
 * @param format     "CSV" (default) or "XLSX"
 * @param filters    optional issue filters snapshot, applied by core-service at generation time
 */
@Schema(description = "CreateIssuesExportRequest")
public record CreateIssuesExportRequest(
        /** ID of the workspace whose issues are exported. */
        @NotNull UUID workspaceId,
        /** ID of the project whose issues are exported. */
        @NotNull UUID projectId,
        @Pattern(regexp = "(?i)^(CSV|XLSX)$", message = "Format must be CSV or XLSX") String format,
        ExportFilters filters
) {
    public String safeFormat() {
        return format == null || format.isBlank() ? "CSV" : format.toUpperCase();
    }

    public ExportFilters safeFilters() {
        return filters == null ? ExportFilters.empty() : filters;
    }
}
