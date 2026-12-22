package com.litetask.ai.infrastructure.health;

import com.litetask.ai.config.ModelCapabilityResolver;
import com.litetask.common.ai.ModelCapability;
import com.litetask.common.ai.support.AiLogSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.regex.Pattern;

/** Actuator health indicator for the local Ollama runtime and configured chat model. */
@Slf4j
@Component
@ConditionalOnProperty(name = "litetask.ai.provider", havingValue = "ollama")
public class OllamaHealthIndicator implements HealthIndicator {

    private final RestClient restClient;
    private final ModelCapabilityResolver capabilityResolver;
    private final String ollamaBaseUrl;

    public OllamaHealthIndicator(RestClient.Builder restClientBuilder,
                                 ModelCapabilityResolver capabilityResolver,
                                 @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String ollamaBaseUrl) {
        this.restClient = restClientBuilder.build();
        this.capabilityResolver = capabilityResolver;
        this.ollamaBaseUrl = trimTrailingSlash(ollamaBaseUrl);
    }

    /**
     * Reports {@code UP} only when the Ollama runtime responds to {@code /api/tags} AND the
     * currently configured chat model name is present in the tag list (matching an optional
     * {@code :tag} suffix). Any error, timeout or missing model yields {@code DOWN} with a
     * sanitized reason and the measured latency.
     */
    @Override
    public Health health() {
        ModelCapability capability = capabilityResolver.current();
        long start = System.nanoTime();
        try {
            String body = restClient.get()
                    .uri(ollamaBaseUrl + "/api/tags")
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(String.class);
            long latencyMs = elapsedMillis(start);
            boolean modelPresent = containsModelName(body, capability.chatModel());
            Health.Builder builder = modelPresent ? Health.up() : Health.down();
            builder.withDetail("provider", capability.provider())
                    .withDetail("baseUrl", capability.baseUrl())
                    .withDetail("model", capability.chatModel())
                    .withDetail("contextWindow", capability.contextWindow())
                    .withDetail("healthLatencyMs", latencyMs)
                    .withDetail("modelPresent", modelPresent);
            log.info("ollama_health provider={} baseUrl={} model={} contextWindow={} healthLatencyMs={} status={}",
                    capability.provider(), capability.baseUrl(), capability.chatModel(), capability.contextWindow(),
                    latencyMs, modelPresent ? "UP" : "DOWN");
            return builder.build();
        } catch (RuntimeException ex) {
            long latencyMs = elapsedMillis(start);
            String reason = AiLogSanitizer.safeMessage(ex.getMessage());
            log.warn("ollama_health provider={} baseUrl={} model={} contextWindow={} healthLatencyMs={} status=DOWN reason={}",
                    capability.provider(), capability.baseUrl(), capability.chatModel(), capability.contextWindow(),
                    latencyMs, reason);
            return Health.down()
                    .withDetail("provider", capability.provider())
                    .withDetail("baseUrl", capability.baseUrl())
                    .withDetail("model", capability.chatModel())
                    .withDetail("contextWindow", capability.contextWindow())
                    .withDetail("healthLatencyMs", latencyMs)
                    .withDetail("reason", reason)
                    .build();
        }
    }

    private static long elapsedMillis(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private static boolean containsModelName(String body, String model) {
        if (body == null || model == null || model.isBlank()) {
            return false;
        }
        // Ollama's /api/tags returns model names with the tag suffix ("gemma4-e2b-128k:latest",
        // "nomic-embed-text:latest", "model:q8_0", ...). Accept either the bare name or
        // name + ":<tag>" so a config value of "gemma4-e2b-128k" matches "gemma4-e2b-128k:latest".
        // The configured value already includes any tag the operator pinned, so the optional
        // group is purely additive — exact matches keep matching.
        String regex = "\\\"name\\\"\\s*:\\s*\\\"" + Pattern.quote(model) + "(?::[A-Za-z0-9_.\\-]+)?\\\"";
        return Pattern.compile(regex).matcher(body).find();
    }

    private static String trimTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            return "http://localhost:11434";
        }
        String trimmed = value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
