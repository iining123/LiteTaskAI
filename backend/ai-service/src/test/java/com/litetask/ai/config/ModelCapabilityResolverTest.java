package com.litetask.ai.config;

import com.litetask.common.ai.ModelCapability;
import com.litetask.common.ai.ModelProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class ModelCapabilityResolverTest {

    @Test
    void resolvesOllamaLocalCapabilityFromConfiguration() {
        ModelProperties modelProperties = new ModelProperties();
        modelProperties.setProvider("ollama");
        modelProperties.setBaseUrl("http://localhost:11434/v1");
        modelProperties.setChatModel("gemma4-e2b-128k");
        modelProperties.setContextWindow(131072);
        modelProperties.setMaxOutputTokens(4096);
        modelProperties.setTimeout(Duration.ofSeconds(180));

        AiProviderProperties providerProperties = new AiProviderProperties();
        providerProperties.setActiveProfile("ollama-local");

        ModelCapability capability = new ModelCapabilityResolver(modelProperties, providerProperties).current();

        assertThat(capability.provider()).isEqualTo("ollama");
        assertThat(capability.baseUrl()).isEqualTo("http://localhost:11434/v1");
        assertThat(capability.chatModel()).isEqualTo("gemma4-e2b-128k");
        assertThat(capability.contextWindow()).isEqualTo(131072);
        assertThat(capability.maxOutputTokens()).isEqualTo(4096);
        assertThat(capability.timeout()).isEqualTo(Duration.ofSeconds(180));
        assertThat(capability.supportsStream()).isTrue();
        assertThat(capability.supportsJsonMode()).isFalse();
        assertThat(capability.profile()).isEqualTo("ollama-local");
    }

    @Test
    void unknownProfileFallsBackToDefaultFlags() {
        ModelProperties modelProperties = new ModelProperties();
        AiProviderProperties providerProperties = new AiProviderProperties();
        providerProperties.setActiveProfile("does-not-exist");

        ModelCapability capability = new ModelCapabilityResolver(modelProperties, providerProperties).current();

        assertThat(capability.profile()).isEqualTo("default");
        assertThat(capability.supportsStream()).isTrue();
        assertThat(capability.supportsJsonMode()).isFalse();
    }
}
