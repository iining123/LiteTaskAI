package com.litetask.core.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * One row in a project's issue trash list
 * ({@code GET /api/v1/projects/{projectId}/issues/trash}).
 *
 * <p>Carries the soft-deleted issue's identity, who deleted it and when, the fixed purge deadline,
 * and a derived {@link #remainingSeconds} / {@link #restorable} so the UI can show the remaining
 * recoverable window and disable restore once it has elapsed.
 *
 * <p>{@link #remainingSeconds} is clamped at 0 (never negative). {@link #restorable} reflects both
 * the time window ({@code now < purge_after}) and the parent project / workspace still being active
 * - not time alone - so an expired or orphaned row shows as not restorable even before the
 * (not-yet-implemented) physical purge job runs.
 */
@Schema(description = "A soft-deleted issue in the project trash list")
public record TrashItemResponse(
        @Schema(description = "Resource type, always ISSUE for this endpoint") String resourceType,
        @Schema(description = "Issue id") UUID resourceId,
        @Schema(description = "Issue title (display name)") String displayName,
        @Schema(description = "Workspace id") UUID workspaceId,
        @Schema(description = "Project id") UUID projectId,
        @Schema(description = "Parent project id") UUID parentId,
        @Schema(description = "User who soft-deleted the issue; null for backfilled / system deletes") UUID deletedBy,
        @Schema(description = "When the issue was soft-deleted") Instant deletedAt,
        @Schema(description = "Purge deadline; restore is allowed only before this instant") Instant purgeAfter,
        @Schema(description = "Seconds left before the purge deadline; clamped at 0") long remainingSeconds,
        @Schema(description = "Whether the issue can still be restored (time window + parent valid)") boolean restorable
) {
}
