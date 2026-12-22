package com.litetask.ai.infrastructure.health;

import com.litetask.ai.config.AiProviderProperties;
import com.litetask.ai.config.ModelCapabilityResolver;
import com.litetask.common.ai.ModelProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OllamaHealthIndicatorTest {

    @Test
    void reportsUpWhenConfiguredModelExists() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://localhost:11434/api/tags"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"models\":[{\"name\":\"gemma4-e2b-128k\"}]}", MediaType.APPLICATION_JSON));

        OllamaHealthIndicator indicator = new OllamaHealthIndicator(builder, resolver(), "http://localhost:11434");

        org.springframework.boot.actuate.health.Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("provider", "ollama");
        assertThat(health.getDetails()).containsEntry("baseUrl", "http://localhost:11434/v1");
        assertThat(health.getDetails()).containsEntry("model", "gemma4-e2b-128k");
        assertThat(health.getDetails()).containsEntry("contextWindow", 131072);
        assertThat(health.getDetails()).containsEntry("modelPresent", true);
        assertThat(health.getDetails()).containsKey("healthLatencyMs");
        assertThat(health.getDetails()).doesNotContainKeys("apiKey", "api-key", "Authorization", "secret");
        server.verify();
    }

    @Test
    void reportsUpWhenOllamaTagsListsModelWithLatestSuffix() {
        // Real Ollama /api/tags returns every model with its tag suffix
        // ("gemma4-e2b-128k:latest"). The configured value is the bare name. The health
        // indicator must accept the suffixed form — historically it didn't and the actuator
        // reported DOWN even though the model was loaded and serving requests.
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://localhost:11434/api/tags"))
                .andRespond(withSuccess(
                        "{\"models\":[{\"name\":\"gemma4-e2b-128k:latest\"},{\"name\":\"nomic-embed-text:latest\"}]}",
                        MediaType.APPLICATION_JSON));

        OllamaHealthIndicator indicator = new OllamaHealthIndicator(builder, resolver(), "http://localhost:11434");

        org.springframework.boot.actuate.health.Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("modelPresent", true);
        server.verify();
    }

    @Test
    void reportsDownWhenModelMissingDespiteOtherTagsPresent() {
        // Negative guard for the regex: a different model that happens to share a prefix
        // must not match. "gemma4-e2b-128k-large" would falsely satisfy a substring check,
        // so we keep the anchor on `\"` after the optional tag group.
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://localhost:11434/api/tags"))
                .andRespond(withSuccess(
                        "{\"models\":[{\"name\":\"gemma4-e2b-128k-large:latest\"}]}",
                        MediaType.APPLICATION_JSON));

        OllamaHealthIndicator indicator = new OllamaHealthIndicator(builder, resolver(), "http://localhost:11434");

        org.springframework.boot.actuate.health.Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).containsEntry("modelPresent", false);
        server.verify();
    }

    @Test
    void reportsDownWithSanitizedReasonOnFailure() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://localhost:11434/api/tags"))
                .andRespond(withServerError().body("api_key=sk-super-secret-value"));

        OllamaHealthIndicator indicator = new OllamaHealthIndicator(builder, resolver(), "http://localhost:11434");

        org.springframework.boot.actuate.health.Health health = indicator.health();

        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(String.valueOf(health.getDetails().get("reason"))).doesNotContain("sk-super-secret-value");
        assertThat(health.getDetails()).containsEntry("provider", "ollama");
        assertThat(health.getDetails()).containsKey("healthLatencyMs");
        server.verify();
    }

    private static ModelCapabilityResolver resolver() {
        ModelProperties modelProperties = new ModelProperties();
        modelProperties.setProvider("ollama");
        modelProperties.setBaseUrl("http://localhost:11434/v1");
        modelProperties.setChatModel("gemma4-e2b-128k");
        modelProperties.setContextWindow(131072);
        modelProperties.setMaxOutputTokens(4096);
        modelProperties.setTimeout(Duration.ofSeconds(180));

        AiProviderProperties providerProperties = new AiProviderProperties();
        providerProperties.setActiveProfile("ollama-local");
        return new ModelCapabilityResolver(modelProperties, providerProperties);
    }
}
