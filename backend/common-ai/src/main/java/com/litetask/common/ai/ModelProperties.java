package com.litetask.common.ai;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Common-AI model profile properties.
 * <p>
 * The actual chat / embedding model is configured via Spring AI starters
 * (spring.ai.openai.* / spring.ai.ollama.*). These properties only describe
 * non-Spring-AI metadata used by ai-service for logging, quotas and
 * provider selection.
 */
@Data
@ConfigurationProperties(prefix = "litetask.ai")
public class ModelProperties {

    /** Provider tag used for ai-invocation log enrichment, e.g. "openai", "ollama", "stub". */
    private String provider = "stub";

    /** Display base URL for logging only. API keys and query parameters must not be included. */
    private String baseUrl = "stub://local";

    /** Display model name for logging only. The actual model name is owned by Spring AI starters. */
    private String chatModel = "stub-chat";

    /** Display embedding model name for logging only. */
    private String embeddingModel = "stub-embedding";

    /** Max input context window the active chat model supports. */
    private int contextWindow = 8192;

    /** Daily per-user quota for AI calls. */
    private long dailyQuotaPerUser = 200;

    /** Hard ceiling on output tokens for chat operations. */
    private int maxOutputTokens = 1024;

    /** Provider call timeout used in logs and current model metadata. */
    private Duration timeout = Duration.ofSeconds(30);
}
