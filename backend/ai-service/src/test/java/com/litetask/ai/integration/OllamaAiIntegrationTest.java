package com.litetask.ai.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Opt-in real Ollama smoke test. Default test runs skip this class, so CI and developer machines do
 * not need a local model unless LITETASK_RUN_OLLAMA_TESTS=true is explicitly set.
 */
@EnabledIfEnvironmentVariable(named = "LITETASK_RUN_OLLAMA_TESTS", matches = "true")
class OllamaAiIntegrationTest {

    private final RestClient restClient = RestClient.create();

    @Test
    void localOllamaChatEndpointResponds() {
        String baseUrl = trimTrailingSlash(System.getenv().getOrDefault("LITETASK_OLLAMA_BASE_URL", "http://localhost:11434"));
        String model = System.getenv().getOrDefault("LITETASK_AI_CHAT_MODEL", "gemma4-e2b-128k");

        String body = """
                {"model":"%s","messages":[{"role":"user","content":"Reply ok in one word."}],"stream":false}
                """.formatted(escapeJson(model));

        String response = restClient.post()
                .uri(baseUrl + "/api/chat")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);

        assertThat(response).contains("message");
    }

    @Test
    void openAiCompatibleEndpointsRespond() {
        String baseUrl = trimTrailingSlash(System.getenv().getOrDefault(
                "LITETASK_AI_BASE_URL", "http://localhost:11434/v1"));
        String apiKey = System.getenv().getOrDefault("LITETASK_AI_API_KEY", "ollama-local");
        String model = System.getenv().getOrDefault("LITETASK_AI_CHAT_MODEL", "gemma4-e2b-128k");

        String models = restClient.get()
                .uri(baseUrl + "/models")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .retrieve()
                .body(String.class);
        assertThat(models).contains("\"data\"");

        String request = """
                {"model":"%s","messages":[{"role":"user","content":"Reply ok in one word."}],"stream":false}
                """.formatted(escapeJson(model));
        String completion = restClient.post()
                .uri(baseUrl + "/chat/completions")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(request)
                .retrieve()
                .body(String.class);

        assertThat(completion).contains("\"choices\"");
    }

    private static String trimTrailingSlash(String value) {
        String trimmed = value == null || value.isBlank() ? "http://localhost:11434" : value.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
