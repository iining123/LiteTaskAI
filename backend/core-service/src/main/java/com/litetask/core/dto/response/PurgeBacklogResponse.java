package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

/**
 * Read-only purge-backlog report (plan §16.2 dry-run). Counts of expired-but-not-yet-purged rows
 * per resource type ({@code deleted_at IS NOT NULL AND purge_after <= now}) - exactly what the next
 * purge run would claim. Returned by the backlog endpoint; it does NOT trigger a purge.
 */
@Schema(description = "Purge backlog counts per resource type")
public record PurgeBacklogResponse(
        @Schema(description = "Expired soft-deleted workspaces pending purge") long workspaces,
        @Schema(description = "Expired soft-deleted projects pending purge") long projects,
        @Schema(description = "Expired soft-deleted issues pending purge") long issues,
        @Schema(description = "Expired soft-deleted comments pending purge") long comments,
        @Schema(description = "Expired soft-deleted issue states pending purge") long states,
        @Schema(description = "Expired soft-deleted issue labels pending purge") long labels,
        @Schema(description = "The cutoff instant the counts were computed at") Instant now) {
}
