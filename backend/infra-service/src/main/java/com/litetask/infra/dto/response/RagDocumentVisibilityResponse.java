package com.litetask.infra.dto.response;

import java.util.Set;
import java.util.UUID;

/**
 * Response to {@link com.litetask.infra.dto.request.RagDocumentVisibilityRequest}: the subset of
 * requested document ids whose {@code project_documents} row is still active.
 */
public record RagDocumentVisibilityResponse(Set<UUID> visibleDocumentIds) {
}
