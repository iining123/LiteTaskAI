package com.litetask.ai.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * Applies {@link AiProviderProperties#getConnectTimeout()} and {@link AiProviderProperties#getReadTimeout()}
 * to every {@link RestClient} Spring AI builds.
 *
 * <p>Spring AI's OpenAI / Ollama auto-configurations accept an
 * {@link ObjectProvider}{@code <RestClient.Builder>} and call {@code .requestFactory(...)} on it
 * when constructing their HTTP clients. By registering a {@link RestClientCustomizer} we layer
 * our timeouts on top of whatever builder Spring AI receives, so the configured
 * {@code litetask.ai.provider-config.read-timeout} actually reaches the wire instead of being
 * decorative configuration.
 *
 * <p>The same timeouts also apply to any {@link RestClient} Spring Boot itself creates
 * (health checks, etc.) - that is the desired behaviour for ai-service.
 */
@Configuration
public class AiRestClientTimeoutConfig {

    /**
     * Registers a {@link RestClientCustomizer} that applies the configured connect and read
     * timeouts to the request factory of every {@link RestClient} Spring AI (and Spring Boot)
     * builds, so {@code litetask.ai.provider-config.*-timeout} actually reaches the wire.
     */
    @Bean
    public RestClientCustomizer aiRestClientTimeoutCustomizer(AiProviderProperties properties) {
        return builder -> builder.requestFactory(buildRequestFactory(properties));
    }

    private static ClientHttpRequestFactory buildRequestFactory(AiProviderProperties properties) {
        Duration connect = properties.getConnectTimeout() == null ? Duration.ofSeconds(5) : properties.getConnectTimeout();
        Duration read = properties.getReadTimeout() == null ? Duration.ofSeconds(30) : properties.getReadTimeout();
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(connect)
                .withReadTimeout(read);
        return ClientHttpRequestFactoryBuilder.detect().build(settings);
    }
}
