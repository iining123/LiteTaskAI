package com.litetask.core.dto.response;

import java.util.Set;
import java.util.UUID;

/**
 * Response to {@link com.litetask.core.dto.request.RagSourceVisibilityRequest}: the subset of the
 * requested source ids that are still visible (active). ai-service drops any candidate whose
 * sourceId is NOT in this set.
 */
public record RagSourceVisibilityResponse(
        /** Source ids still visible (active); ai-service drops any candidate whose sourceId is not in this set. */
        Set<UUID> visibleSourceIds
) {
}
