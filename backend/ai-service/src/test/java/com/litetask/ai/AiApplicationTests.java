package com.litetask.ai;

import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.application.LlmClient;
import com.litetask.ai.infrastructure.mapper.AiConversationMapper;
import com.litetask.ai.infrastructure.mapper.AiMessageMapper;
import com.litetask.ai.infrastructure.mapper.AiUsageLogMapper;
import com.litetask.ai.testsupport.RagTestSupport;
import com.litetask.ai.testsupport.StubChatModel;
import com.litetask.ai.testsupport.FakeLlmClient;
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

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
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
        // Ollama's OllamaApiAutoConfiguration is nested and not in the imports file, so we
        // can't exclude it. Provide a dummy URL so its eager bean creation does not blow up.
        "spring.ai.ollama.base-url=http://localhost:11434"
})
@Import({AiApplicationTests.TestBeans.class, RagTestSupport.class})
class AiApplicationTests {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean
    private AiConversationMapper aiConversationMapper;

    @MockBean
    private AiMessageMapper aiMessageMapper;

    @MockBean
    private AiUsageLogMapper aiUsageLogMapper;

    @MockBean
    private StringRedisTemplate stringRedisTemplate;

    @MockBean
    private AiCoreClient aiCoreClient;

    @Test
    void contextLoads() {
    }

    @Test
    void openApiDocsReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");
    }

    /** Provides a stub ChatModel so no real OpenAI/Ollama provider is required during tests. */
    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        public ChatModel chatModel() {
            return new StubChatModel().respondWith("stub-test-response");
        }

        @Bean
        @Primary
        public LlmClient llmClient() {
            return new FakeLlmClient().respondWith("fake-test-response");
        }
    }
}
