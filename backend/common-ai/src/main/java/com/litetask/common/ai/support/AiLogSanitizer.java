package com.litetask.common.ai.support;

import java.util.regex.Pattern;

/**
 * Sanitizer dedicated to ai-service local invocation logs.
 * <p>
 * Strict policy: never log API keys, JWT tokens, full prompts, full model responses,
 * full document text or embedding vectors. Only digests / lengths / metadata are allowed.
 */
public final class AiLogSanitizer {

    /** Forbidden marker used when a caller accidentally tries to log raw content. */
    public static final String REDACTED = "[REDACTED]";

    /** Hard cap for any error message that may slip through; provider exception text can be huge. */
    public static final int MAX_SAFE_MESSAGE_LENGTH = 200;

    private static final Pattern API_KEY_PATTERN =
            Pattern.compile("(?i)(sk-[A-Za-z0-9_-]{6,}|Bearer\\s+[A-Za-z0-9._-]+|api[_-]?key\\s*[=:]\\s*\\S+)");

    private static final Pattern JWT_PATTERN =
            Pattern.compile("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    private static final Pattern EMBEDDING_VECTOR_PATTERN =
            Pattern.compile("\\[(\\s*-?\\d+(\\.\\d+)?\\s*,){5,}");

    /**
     * Quoted strings of length &gt; 80 chars - very likely to be prompt / response /
     * document text echoed back inside a provider exception. We do not try to
     * preserve structure; we just redact the whole quoted block.
     */
    private static final Pattern LONG_QUOTED_BLOCK_PATTERN =
            Pattern.compile("\"[^\"]{80,}\"");

    private AiLogSanitizer() {
    }

    /**
     * Returns a short digest of arbitrary text suitable for log fields.
     * Never returns the original content.
     */
    public static String digest(String content) {
        if (content == null) {
            return "<null>";
        }
        if (content.isEmpty()) {
            return "<empty>";
        }
        int length = content.length();
        int hash = content.hashCode();
        return "len=" + length + ",hash=" + Integer.toHexString(hash);
    }

    /**
     * Sanitize an arbitrary string by stripping API keys, JWT tokens and embedding vectors.
     * For prompt or response content, prefer {@link #digest(String)} or
     * {@link #safeMessageMeta(String, int)}.
     */
    public static String sanitize(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String result = API_KEY_PATTERN.matcher(value).replaceAll(REDACTED);
        result = JWT_PATTERN.matcher(result).replaceAll(REDACTED);
        result = EMBEDDING_VECTOR_PATTERN.matcher(result).replaceAll("[VECTOR_REDACTED");
        return result;
    }

    /**
     * Prepare a provider / library exception message for safe logging.
     * <p>
     * Defense in depth: provider exceptions are known to echo the request body or the
     * model response back to the caller. We:
     * <ul>
     *   <li>strip API keys / Bearer / JWT</li>
     *   <li>strip embedding vectors</li>
     *   <li>redact long quoted blocks (likely prompt / response payloads)</li>
     *   <li>truncate to {@link #MAX_SAFE_MESSAGE_LENGTH} characters</li>
     * </ul>
     * Returns {@code "<null>"} or {@code "<empty>"} for missing input.
     */
    public static String safeMessage(String value) {
        if (value == null) {
            return "<null>";
        }
        if (value.isEmpty()) {
            return "<empty>";
        }
        String stripped = sanitize(value);
        stripped = LONG_QUOTED_BLOCK_PATTERN.matcher(stripped).replaceAll(REDACTED);
        // Newlines inside an exception message break the per-line log format.
        stripped = stripped.replace('\r', ' ').replace('\n', ' ');
        if (stripped.length() > MAX_SAFE_MESSAGE_LENGTH) {
            return stripped.substring(0, MAX_SAFE_MESSAGE_LENGTH) + "...(truncated)";
        }
        return stripped;
    }

    /**
     * Build a safe meta description for a chat message: role, length and digest.
     * Never includes the actual content.
     */
    public static String safeMessageMeta(String role, int contentLength) {
        return "role=" + (role == null ? "<null>" : role) + ",len=" + contentLength;
    }

    /**
     * Reject any attempt to log raw embedding vectors.
     */
    public static String embeddingMeta(int dimensions) {
        return "embedding(dim=" + dimensions + ")=" + REDACTED;
    }
}
