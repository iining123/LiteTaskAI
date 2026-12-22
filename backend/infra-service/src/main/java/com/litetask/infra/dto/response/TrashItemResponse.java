package com.litetask.infra.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.UUID;

/**
 * One row in a File or Project Document trash list. Carries the soft-deleted resource's identity,
 * the fixed purge deadline, and a derived {@code remainingSeconds} / {@code restorable} flag so the
 * UI can show the remaining 30-day window and disable restore once it has elapsed.
 *
 * <p>{@code restorable} here is time-based only (the per-row S3 {@code HeadObject} check is too
 * expensive to run for a whole page); the restore endpoint itself re-checks object existence and
 * the deadline before reviving the metadata.
 */
@Schema(description = "A soft-deleted file or document in the trash list")
public record TrashItemResponse(
        @Schema(description = "Resource type: FILE or DOCUMENT") String resourceType,
        @Schema(description = "Resource id (fileId or documentId)") UUID resourceId,
        @Schema(description = "Display name (filename or document title)") String displayName,
        @Schema(description = "Workspace id") UUID workspaceId,
        @Schema(description = "Project id") UUID projectId,
        @Schema(description = "User who soft-deleted the resource") UUID deletedBy,
        @Schema(description = "When the resource was soft-deleted") Instant deletedAt,
        @Schema(description = "Purge deadline; restore is allowed only before this instant") Instant purgeAfter,
        @Schema(description = "Seconds left before the purge deadline; clamped at 0") long remainingSeconds,
        @Schema(description = "Whether the resource can still be restored (time window only)") boolean restorable
) {
}
