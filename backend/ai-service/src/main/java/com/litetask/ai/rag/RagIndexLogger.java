package com.litetask.ai.rag;

import com.litetask.common.ai.support.AiLogSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Writes structured RAG indexing + retrieval summary events to the dedicated
 * {@code logs/ai-service/rag-index.log} (logger name {@code com.litetask.ai.rag}, wired in
 * {@code logback-spring.xml}, 200MB total cap).
 *
 * <p><b>Strict sanitization policy</b>: these events ONLY ever carry counts / ids / latency /
 * error codes — never document full text, full chunks, embedding float arrays, the full user
 * question or the full model answer. Every string field additionally passes through
 * {@link AiLogSanitizer#safeMessage(String)} as defence in depth so a future caller mistake
 * still cannot leak raw content.
 */
@Component
public class RagIndexLogger {

    private static final Logger LOG = LoggerFactory.getLogger("com.litetask.ai.rag");

    /** Log the start of an indexing run (ids and counts only, never document content). */
    public void indexStart(UUID eventId, UUID workspaceId, UUID projectId,
                           RagSourceType sourceType, UUID sourceId, String filename, int contentLength) {
        LOG.info("event=rag_index_start traceId={} eventId={} workspaceId={} projectId={} sourceType={} sourceId={} filename={} contentLength={}",
                traceId(), eventId, workspaceId, projectId, sourceType, sourceId,
                safe(filename), contentLength);
    }

    /** Log the result of chunking: chunk count and the chunk size range in tokens. */
    public void indexChunked(UUID eventId, UUID sourceId, int chunkCount, String chunkSizeRange, int overlapTokens) {
        LOG.info("event=rag_index_chunked traceId={} eventId={} sourceId={} chunkCount={} chunkSizeRange={} overlapTokens={}",
                traceId(), eventId, sourceId, chunkCount, safe(chunkSizeRange), overlapTokens);
    }

    /** Log a completed embedding call: chunk count, embedding model and latency. */
    public void embeddingDone(UUID eventId, UUID sourceId, int chunkCount, String embeddingModel, long latencyMs) {
        LOG.info("event=rag_embedding_done traceId={} eventId={} sourceId={} chunkCount={} embeddingModel={} latencyMs={}",
                traceId(), eventId, sourceId, chunkCount, safe(embeddingModel), latencyMs);
    }

    /** Log a completed index: inserted and deleted-old counts plus total latency. */
    public void indexDone(UUID eventId, UUID sourceId, int insertedCount, int deletedOldCount, long latencyMs) {
        LOG.info("event=rag_index_done traceId={} eventId={} sourceId={} insertedCount={} deletedOldCount={} latencyMs={}",
                traceId(), eventId, sourceId, insertedCount, deletedOldCount, latencyMs);
    }

    /** Log an indexing failure: error code, sanitized error summary and whether it is retryable. */
    public void indexError(UUID eventId, UUID sourceId, String errorCode, String errorMessageSummary, boolean retryable) {
        LOG.warn("event=rag_index_error traceId={} eventId={} sourceId={} errorCode={} errorMessageSummary={} retryable={}",
                traceId(), eventId, sourceId, safe(errorCode), safe(errorMessageSummary), retryable);
    }

    /** Log a retrieval: scoped ids, topK, similarity threshold, returned count and latency. */
    public void search(UUID userId, UUID workspaceId, UUID projectId, int topK, double scoreThreshold,
                       int returnedSources, long latencyMs) {
        LOG.info("event=rag_search traceId={} userId={} workspaceId={} projectId={} topK={} scoreThreshold={} returnedSources={} latencyMs={}",
                traceId(), userId, workspaceId, projectId, topK, scoreThreshold, returnedSources, latencyMs);
    }

    private static String traceId() {
        return MDC.get("traceId");
    }

    private static String safe(String value) {
        return AiLogSanitizer.safeMessage(value);
    }
}
