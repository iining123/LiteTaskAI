package com.litetask.ai.config;

import com.litetask.common.ai.ModelCapability;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Logs the active, non-secret AI provider configuration once the service is ready. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiProviderStartupLogger {

    private final ModelCapabilityResolver capabilityResolver;

    /**
     * Logs the active, non-secret provider metadata (provider, base URL, model, context
     * window, max output tokens, timeout) once the application is ready. The resolver only
     * exposes displayable values, so no credentials or API keys are ever logged.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void logProvider() {
        ModelCapability capability = capabilityResolver.current();
        log.info("ai_provider_ready provider={} baseUrl={} model={} contextWindow={} maxOutputTokens={} timeout={} healthLatencyMs={}",
                capability.provider(), capability.baseUrl(), capability.chatModel(), capability.contextWindow(),
                capability.maxOutputTokens(), capability.timeout(), 0);
    }
}
