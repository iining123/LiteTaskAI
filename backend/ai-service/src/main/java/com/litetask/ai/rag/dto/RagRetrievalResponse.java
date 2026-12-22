package com.litetask.ai.rag.dto;

import java.util.List;
import java.util.UUID;

/** Original, scoped source chunks for an external answering agent; no chat generation. */
public record RagRetrievalResponse(List<Source> sources) {
    public record Source(String sourceType, UUID sourceId, Integer chunkIndex,
                         String title, Double score, String snippet) {}
}
