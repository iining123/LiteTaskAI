package com.litetask.core.dto.request;

import java.util.List;
import java.util.UUID;

/**
 * Internal batch visibility check request for RAG source filtering (plan §10.4). ai-service sends
 * the {@code (sourceType, sourceId)} pairs of its vector-search candidates BEFORE building the model
 * context; core returns the subset whose source is still active so deleted content can never enter
 * the prompt even if the {@code rag.*.delete} MQ event is delayed.
 *
 * <p>Only ISSUE and COMMENT sources are sent to core (it owns those tables); DOCUMENT sources are
 * checked against infra-service. The parent project/workspace are NOT re-checked here - the RAG
 * search is already scoped to an active {@code (workspaceId, projectId)} (an /ask against a deleted
 * project fails earlier), so only the source row itself (and, for a comment, its parent issue) can
 * have gone soft-deleted since the vector was written.
 */
public record RagSourceVisibilityRequest(List<SourceRef> sources) {

    /** One RAG candidate: {@code ISSUE} or {@code COMMENT} plus its source id. */
    public record SourceRef(String sourceType, UUID sourceId) {
    }
}
