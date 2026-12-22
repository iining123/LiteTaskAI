package com.litetask.ai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Top-level provider configuration for ai-service.
 * <p>
 * Spring AI starters own the actual provider URL / API key configuration
 * (under {@code spring.ai.openai.*} / {@code spring.ai.ollama.*}). These properties
 * mirror only the cross-cutting AI behaviour ai-service controls itself:
 * timeouts, profile selection and model-tier mapping.
 */
@Data
@ConfigurationProperties(prefix = "litetask.ai.provider-config")
public class AiProviderProperties {

    /** Active model profile name (must match one of {@link ModelProfile}). */
    private String activeProfile = "default";

    /** HTTP read timeout for provider calls. Surfaces as {@link com.litetask.ai.domain.AiErrorCode#AI_PROVIDER_TIMEOUT}. */
    private Duration readTimeout = Duration.ofSeconds(30);

    /** HTTP connect timeout for provider calls. */
    private Duration connectTimeout = Duration.ofSeconds(5);

    /** Soft per-call latency budget. ai-service logs a warning above this threshold. */
    private Duration latencyWarnThreshold = Duration.ofSeconds(10);
}
