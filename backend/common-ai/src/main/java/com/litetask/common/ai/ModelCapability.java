package com.litetask.common.ai;

import java.time.Duration;

/**
 * Safe, displayable capability metadata for the currently configured chat model.
 *
 * <p>It intentionally contains no API key, Authorization header, raw prompt, raw response or
 * embedding data. Business code should depend on this metadata instead of hardcoding provider or
 * model names.
 */
public record ModelCapability(
        String provider,
        String baseUrl,
        String chatModel,
        int contextWindow,
        int maxOutputTokens,
        Duration timeout,
        boolean supportsStream,
        boolean supportsJsonMode,
        String profile
) {
}
