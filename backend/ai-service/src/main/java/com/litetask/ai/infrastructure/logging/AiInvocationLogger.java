package com.litetask.ai.infrastructure.logging;

import com.litetask.common.ai.support.AiLogSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Writes structured invocation events to the dedicated ai-service ai-invocation log.
 * <p>
 * Logger name {@code AI_INVOCATION} is wired in {@code logback-spring.xml} to the
 * {@code logs/ai-service/ai-invocation.log} appender (200MB total cap).
 * <p>
 * The logger NEVER receives:
 * <ul>
 *   <li>API keys / Bearer tokens / JWTs</li>
 *   <li>Full prompts or model responses</li>
 *   <li>Document full text or embedding vectors</li>
 * </ul>
 * Callers must pass digests / lengths / metadata only.
 */
@Component
public class AiInvocationLogger {

    private static final Logger LOG = LoggerFactory.getLogger("AI_INVOCATION");

    /**
     * Logs a successful AI invocation as an {@code INFO} line. Only digests, lengths and
     * metadata are recorded; digests are sanitized once more before writing.
     *
     * @param event the invocation to log
     */
    public void logSuccess(AiInvocationEvent event) {
        LOG.info(
                "operation={} userId={} workspaceId={} projectId={} provider={} model={} latencyMs={} success=true jsonParseStatus={} promptTokens={} completionTokens={} totalTokens={} promptDigest={} responseDigest={}",
                event.operation(),
                event.userId(),
                event.workspaceId(),
                event.projectId(),
                event.provider(),
                event.model(),
                event.latencyMs(),
                event.jsonParseStatus(),
                event.promptTokens(),
                event.completionTokens(),
                event.totalTokens(),
                AiLogSanitizer.sanitize(event.promptDigest()),
                AiLogSanitizer.sanitize(event.responseDigest()));
    }

    /**
     * Logs a failed AI invocation as a {@code WARN} line with a stable error code. The error
     * message is passed through {@link AiLogSanitizer#safeMessage} so only a sanitized summary
     * is recorded, never raw provider output.
     *
     * @param event the invocation to log
     * @param errorCode stable machine-readable error code
     * @param errorMessage raw provider exception message (sanitized before logging)
     */
    public void logFailure(AiInvocationEvent event, String errorCode, String errorMessage) {
        LOG.warn(
                "operation={} userId={} workspaceId={} projectId={} provider={} model={} latencyMs={} success=false jsonParseStatus={} errorCode={} errorMessageSummary={} promptDigest={}",
                event.operation(),
                event.userId(),
                event.workspaceId(),
                event.projectId(),
                event.provider(),
                event.model(),
                event.latencyMs(),
                event.jsonParseStatus(),
                errorCode,
                AiLogSanitizer.safeMessage(errorMessage),
                AiLogSanitizer.sanitize(event.promptDigest()));
    }
}
