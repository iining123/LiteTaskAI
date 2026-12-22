package com.litetask.ai.config;

import java.util.Locale;

/**
 * Logical model profiles ai-service understands. Used for log enrichment and
 * for optionally swapping capability flags reported to clients without
 * changing business code.
 */
public enum ModelProfile {
    /** Default profile (whatever the active spring-ai starter is configured to use). */
    DEFAULT(true, false),
    /** OpenAI-compatible cloud profile. */
    OPENAI_CLOUD(true, true),
    /** Local Ollama profile. */
    OLLAMA_LOCAL(true, false),
    /** In-memory stub profile used by tests; never reaches an external endpoint. */
    STUB(true, true);

    private final boolean supportsStream;
    private final boolean supportsJsonMode;

    ModelProfile(boolean supportsStream, boolean supportsJsonMode) {
        this.supportsStream = supportsStream;
        this.supportsJsonMode = supportsJsonMode;
    }

    public boolean supportsStream() {
        return supportsStream;
    }

    public boolean supportsJsonMode() {
        return supportsJsonMode;
    }

    /**
     * Resolves a config value (e.g. {@code openai-cloud}, {@code ollama-local}) to a
     * {@link ModelProfile}. Matching is case-insensitive and treats {@code -} and {@code _}
     * as equivalent; blank or unknown values fall back to {@link #DEFAULT}.
     *
     * @param value the raw profile value from configuration
     * @return the matching profile, or {@link #DEFAULT} when the value is blank or unknown
     */
    public static ModelProfile fromConfig(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT;
        }
        String normalized = value.trim().replace('-', '_').toUpperCase(Locale.ROOT);
        for (ModelProfile profile : values()) {
            if (profile.name().equals(normalized)) {
                return profile;
            }
        }
        return DEFAULT;
    }
}
