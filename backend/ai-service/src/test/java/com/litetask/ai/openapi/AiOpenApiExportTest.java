package com.litetask.ai.openapi;

import com.litetask.ai.AiApplication;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.mapper.AiConversationMapper;
import com.litetask.ai.infrastructure.mapper.AiMessageMapper;
import com.litetask.ai.infrastructure.mapper.AiUsageLogMapper;
import com.litetask.ai.testsupport.RagTestSupport;
import com.litetask.ai.testsupport.StubChatModel;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M15-5: exports the ai-service OpenAPI document to docs/api/openapi/ai-openapi.json.
 */
@SpringBootTest(
        classes = AiApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=" +
                        "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration," +
                        "com.litetask.common.redis.config.CommonRedisAutoConfiguration," +
                        "com.litetask.common.file.config.CommonFileAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiEmbeddingAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiImageAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiAudioSpeechAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiAudioTranscriptionAutoConfiguration," +
                        "org.springframework.ai.model.openai.autoconfigure.OpenAiModerationAutoConfiguration," +
                        "org.springframework.ai.model.ollama.autoconfigure.OllamaChatAutoConfiguration," +
                        "org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingAutoConfiguration," +
                        "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration",
                "spring.ai.ollama.base-url=http://localhost:11434"
        }
)
@Import({AiOpenApiExportTest.TestBeans.class, RagTestSupport.class})
class AiOpenApiExportTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean private AiConversationMapper aiConversationMapper;
    @MockBean private AiMessageMapper aiMessageMapper;
    @MockBean private AiUsageLogMapper aiUsageLogMapper;
    @MockBean private StringRedisTemplate stringRedisTemplate;
    @MockBean private AiCoreClient aiCoreClient;

    @Test
    void exportOpenApiToDocsFolder() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");

        Path out = resolveDocsPath("ai-openapi.json");
        Files.createDirectories(out.getParent());
        // Normalize springdoc's RANDOM_PORT server URL to the canonical dev port — see
        // InfraOpenApiExportTest for the rationale.
        String normalized = response.getBody().replaceAll(
                "\"url\"\\s*:\\s*\"http://localhost:\\d+\"",
                "\"url\":\"http://localhost:8084\"");
        Files.writeString(out, normalized);
    }

    private static Path resolveDocsPath(String filename) {
        Path cwd = Paths.get("").toAbsolutePath();
        Path repoRoot = "ai-service".equals(cwd.getFileName().toString())
                ? cwd.getParent() : cwd;
        return repoRoot.resolve("docs/api/openapi").resolve(filename);
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        public ChatModel chatModel() {
            return new StubChatModel().respondWith("stub-test-response");
        }
    }
}
