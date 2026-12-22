package com.litetask.common.core.util;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility for masking sensitive values in logs and request bodies.
 *
 * <p>Masking is fail-closed: a value whose key is recognised as sensitive is always masked, and
 * even an innocuously-named key is masked when its value obviously carries a credential (a raw
 * JWT, a {@code "Bearer <token>"} value, or an {@code sk-...} OpenAI-style key). This catches
 * accidental leaks of tokens into headers or query parameters named after something benign.
 * {@link #maskBody(String)} first masks keyed fields in JSON or form-encoded bodies, then
 * blanket-scrubs any free-form credentials that survived the keyed pass.
 *
 * <p>The class is stateless and thread-safe; all matching state lives in immutable patterns.
 */
public class SensitiveDataMasker {

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "oldpassword", "newpassword", "confirmpassword", "passwordhash",
            "token", "accesstoken", "refreshtoken", "resettoken", "idtoken", "id_token",
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "secret", "clientsecret", "apikey", "api-key", "privatekey",
            "jwt", "bearer", "x-api-key");

    /** Free-form value pattern: a raw JWT shows up as eyJ-base64.base64.base64 . */
    private static final Pattern BARE_JWT_PATTERN = Pattern.compile(
            "eyJ[A-Za-z0-9_-]+?\\.[A-Za-z0-9_-]+?\\.[A-Za-z0-9_-]+");

    /** Free-form value pattern: anything starting with "Bearer <token>". */
    private static final Pattern BEARER_VALUE_PATTERN = Pattern.compile(
            "(?i)^Bearer\\s+\\S+");

    /** Free-form value pattern: OpenAI-style API key. */
    private static final Pattern OPENAI_KEY_PATTERN = Pattern.compile(
            "sk-[A-Za-z0-9_-]{16,}");

    private static final Pattern JSON_SENSITIVE_PATTERN;

    static {
        StringBuilder sb = new StringBuilder();
        for (String key : SENSITIVE_KEYS) {
            if (sb.length() > 0) sb.append("|");
            sb.append(key);
        }
        JSON_SENSITIVE_PATTERN = Pattern.compile(
                "\"(?i)(" + sb + ")\"\\s*:\\s*\"([^\"]*)\"",
                Pattern.CASE_INSENSITIVE);
    }

    /**
     * Masks {@code value} when its key is sensitive or the value itself carries a credential;
     * otherwise returns the value unchanged.
     *
     * @param key   the parameter/header/field name the value belongs to
     * @param value the value to inspect and possibly mask
     * @return a masked form of {@code value} when sensitive, else the original value
     */
    public static String mask(String key, String value) {
        if (value == null || key == null) {
            return value;
        }
        if (isSensitive(key)) {
            return maskValue(value);
        }
        // Defensive: even when the key is innocuous, a value that obviously carries a credential
        // (raw JWT, "Bearer ...", "sk-..." OpenAI-style key) must still be masked. This catches
        // accidental leaks where a token landed in a non-sensitive-named header / query param.
        if (containsCredentialPattern(value)) {
            return maskValue(value);
        }
        return value;
    }

    private static boolean containsCredentialPattern(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        return BEARER_VALUE_PATTERN.matcher(value).find()
                || BARE_JWT_PATTERN.matcher(value).find()
                || OPENAI_KEY_PATTERN.matcher(value).find();
    }

    /**
     * Returns whether {@code key} names a sensitive field.
     *
     * @param key the key to test, matched case-insensitively
     * @return {@code true} if the key is sensitive, else {@code false}
     */
    public static boolean isSensitive(String key) {
        if (key == null) {
            return false;
        }
        return SENSITIVE_KEYS.contains(key.toLowerCase());
    }

    /**
     * Masks sensitive fields in a JSON or form-encoded request body, then scrubs any remaining
     * free-form credentials (raw JWTs, {@code Bearer} values, OpenAI-style keys).
     *
     * @param body the request body to mask
     * @return the body with sensitive values masked; a {@code null} or empty input is returned
     *     unchanged
     */
    public static String maskBody(String body) {
        if (body == null || body.isEmpty()) {
            return body;
        }
        String trimmed = body.trim();
        String afterKeyedMask;
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            afterKeyedMask = maskJsonBody(trimmed);
        } else {
            afterKeyedMask = maskFormBody(trimmed);
        }
        // Second pass: blanket-scrub any raw JWT, "Bearer ..." or OpenAI-style key that
        // survived the keyed pass — e.g. a token embedded in a plain string field.
        return scrubFreeFormCredentials(afterKeyedMask);
    }

    private static String scrubFreeFormCredentials(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String out = BARE_JWT_PATTERN.matcher(value).replaceAll("[REDACTED-JWT]");
        out = OPENAI_KEY_PATTERN.matcher(out).replaceAll("[REDACTED-APIKEY]");
        // Avoid mangling JSON key strings like "Bearer": "...".
        out = out.replaceAll("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+", "Bearer [REDACTED]");
        return out;
    }

    private static String maskJsonBody(String json) {
        Matcher matcher = JSON_SENSITIVE_PATTERN.matcher(json);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String value = matcher.group(2);
            String masked = maskValue(value);
            matcher.appendReplacement(result,
                    "\"" + key + "\":\"" + Matcher.quoteReplacement(masked) + "\"");
        }
        matcher.appendTail(result);
        return result.toString();
    }

    private static String maskFormBody(String body) {
        String[] pairs = body.split("&");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            String pair = pairs[i];
            int idx = pair.indexOf("=");
            if (idx > 0) {
                String key = pair.substring(0, idx);
                String value = pair.substring(idx + 1);
                sb.append(key).append("=").append(mask(key, value));
            } else {
                sb.append(pair);
            }
            if (i < pairs.length - 1) {
                sb.append("&");
            }
        }
        return sb.toString();
    }

    private static String maskValue(String value) {
        if (value == null) {
            return null;
        }
        if (value.length() <= 6) {
            return "******";
        }
        return value.substring(0, 2) + "****" + value.substring(value.length() - 2);
    }
}
