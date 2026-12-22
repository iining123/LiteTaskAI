package com.litetask.ai.infrastructure.logging;

import com.litetask.common.ai.support.AiLogSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Writes lifecycle-summary log lines for the M11 SSE streaming endpoint.
 * <p>
 * Logger name {@code AI_SSE_STREAM} is wired in {@code logback-spring.xml} to the
 * {@code logs/ai-service/sse-stream.log} appender (100MB total cap).
 * <p>
 * STRICT POLICY:
 * <ul>
 *   <li>NEVER log raw delta tokens or the accumulated assistant text.</li>
 *   <li>ONLY summary fields: counts, lengths, latency, error code, finish reason.</li>
 *   <li>Provider exception messages must be passed through {@link AiLogSanitizer#safeMessage}.</li>
 *   <li>Every {@code stream_start} must be paired with exactly one of
 *       {@code stream_done}, {@code stream_error} or {@code stream_client_disconnect}.</li>
 * </ul>
 */
@Component
public class AiSseStreamLogger {

    private static final Logger LOG = LoggerFactory.getLogger("AI_SSE_STREAM");

    /**
     * Logs the start of an SSE stream. Must be paired with exactly one of {@link #logDone},
     * {@link #logError}, {@link #logClientDisconnect} or {@link #logClientTimeout}.
     */
    public void logStart(UUID conversationId,
                         UUID userId,
                         UUID workspaceId,
                         UUID projectId,
                         String operation,
                         String provider,
                         String model,
                         long timeoutSeconds) {
        LOG.info("event=stream_start conversationId={} userId={} workspaceId={} projectId={} "
                        + "operation={} provider={} model={} timeoutSeconds={}",
                conversationId, userId, workspaceId, projectId,
                operation, provider, model, timeoutSeconds);
    }

    /**
     * Periodic summary line for in-flight delta volume. Callers SHOULD NOT call this per-token;
     * either omit it entirely or call it once at stream end.
     */
    public void logDeltaSummary(UUID conversationId,
                                int deltaCount,
                                int generatedChars,
                                long elapsedMs) {
        LOG.info("event=stream_delta_summary conversationId={} deltaCount={} generatedChars={} elapsedMs={}",
                conversationId, deltaCount, generatedChars, elapsedMs);
    }

    /**
     * Logs a successful stream completion with aggregate character/token counts, latency and
     * the finish reason. No raw assistant text is ever logged.
     */
    public void logDone(UUID conversationId,
                        String finishReason,
                        int totalChars,
                        int deltaCount,
                        long latencyMs,
                        Integer inputTokens,
                        Integer outputTokens) {
        LOG.info("event=stream_done conversationId={} finishReason={} totalChars={} deltaCount={} "
                        + "latencyMs={} inputTokens={} outputTokens={}",
                conversationId, finishReason, totalChars, deltaCount,
                latencyMs, inputTokens, outputTokens);
    }

    /**
     * Logs a stream failure. The error message is passed through
     * {@link AiLogSanitizer#safeMessage} so only a sanitized summary is written.
     */
    public void logError(UUID conversationId,
                         String errorCode,
                         String errorMessage,
                         long latencyMs) {
        LOG.warn("event=stream_error conversationId={} errorCode={} latencyMs={} errorMessage={}",
                conversationId, errorCode, latencyMs,
                AiLogSanitizer.safeMessage(errorMessage));
    }

    /**
     * Logs the client disconnecting before the stream finished, including whether the SSE
     * concurrency slot was released.
     */
    public void logClientDisconnect(UUID conversationId,
                                    long elapsedMs,
                                    boolean releasedConcurrency) {
        LOG.info("event=stream_client_disconnect conversationId={} elapsedMs={} releasedConcurrency={}",
                conversationId, elapsedMs, releasedConcurrency);
    }

    /**
     * Logs a stream that exceeded the configured timeout, including whether the SSE
     * concurrency slot was released.
     */
    public void logClientTimeout(UUID conversationId,
                                 long elapsedMs,
                                 boolean releasedConcurrency) {
        LOG.warn("event=stream_client_timeout conversationId={} elapsedMs={} releasedConcurrency={}",
                conversationId, elapsedMs, releasedConcurrency);
    }
}
