package com.litetask.ai.infrastructure.logging;

import lombok.Builder;

import java.util.UUID;

/**
 * Carrier object for AI invocation logs.
 * Only digests / lengths / metadata are recorded - never raw prompt / response / vectors.
 */
@Builder
public record AiInvocationEvent(
        String operation,
        UUID userId,
        UUID workspaceId,
        UUID projectId,
        String provider,
        String model,
        long latencyMs,
        Integer promptTokens,
        Integer completionTokens,
        Integer totalTokens,
        String promptDigest,
        String responseDigest,
        String jsonParseStatus
) {
}
