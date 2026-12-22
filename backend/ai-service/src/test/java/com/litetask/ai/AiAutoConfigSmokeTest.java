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
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Smoke test that intentionally does NOT exclude the Spring AI auto-configurations.
 * <p>
 * This catches the historical failure mode where both
 * {@code spring-ai-starter-model-openai} and {@code spring-ai-starter-model-ollama}
 * are on the classpath and both default to {@code matchIfMissing=true} on
 * {@code spring.ai.model.chat}. Without an explicit selector in
 * {@code application.yml} Spring would create two ChatModel beans and fail with
 * {@code NoUniqueBeanDefinitionException}. M13 defaults the application selector
 * to {@code spring.ai.model.chat=ollama}, which this test relies on.
 * <p>
 * The Ollama auto-config still runs (it would normally talk to local Ollama on
 * first chat call), but we replace its ChatModel bean with a {@link StubChatModel}
 * via a {@code @Primary @TestConfiguration} so no real HTTP is performed.
 */
@SpringBootTest(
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
                        "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration"
                // NOTE: Spring AI OpenAI / Ollama auto-configurations are deliberately
                // NOT excluded - this is what makes the test catch a missing
                // spring.ai.model.chat selector in application.yml. PgVector is excluded
                // because this context has no DataSource; RagTestSupport supplies a VectorStore.
        }
)
@Import({AiAutoConfigSmokeTest.TestBeans.class, RagTestSupport.class})
class AiAutoConfigSmokeTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ApplicationContext applicationContext;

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

    @Autowired
    private ChatModel chatModel;

    @Test
    void contextLoadsWithSpringAiAutoConfigurationsEnabled() {
        // If we got here, the application started without NoUniqueBeanDefinitionException,
        // which means spring.ai.model.chat is correctly pinned in application.yml.
        assertThat(chatModel).isInstanceOf(StubChatModel.class);
    }

    /**
     * Verifies that the {@code spring.ai.model.chat=ollama} selector in
     * {@code application.yml} actually prevents the OpenAI ChatModel from being
     * auto-configured. Without this selector both providers would register a
     * ChatModel bean (both have {@code matchIfMissing=true}), causing
     * {@code NoUniqueBeanDefinitionException} at {@code AiChatClientConfig}.
     * <p>
     * With the selector set to {@code ollama} we expect exactly two ChatModel beans:
     * the auto-configured {@code ollamaChatModel} and our test {@code stubChatModel}.
     * If the selector were missing, {@code openAiChatModel} would also appear.
     */
    @Test
    void onlyOllamaChatModelIsAutoConfigured() {
        String[] chatModelBeans = applicationContext.getBeanNamesForType(ChatModel.class);
        assertThat(chatModelBeans)
                .as("Expected exactly ollamaChatModel + stubChatModel; "
                        + "if openAiChatModel is present the spring.ai.model.chat selector is missing")
                .hasSize(2)
                .contains("ollamaChatModel")
                .doesNotContain("openAiChatModel");
    }

    @Test
    void openApiDocsReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");
    }

    @TestConfiguration
    static class TestBeans {
        /**
         * Replaces the Ollama auto-configured ChatModel with an in-memory stub so the
         * test never reaches a real provider. {@code @Primary} is required because the
         * Ollama auto-config still contributes its own bean (we only disabled the
         * conflict via the model selector, not by removing the starter).
         */
        @Bean
        @Primary
        public ChatModel chatModel() {
            return new StubChatModel().respondWith("stub-smoke-response");
        }

        @Bean
        @Primary
        public LlmClient llmClient() {
            return new FakeLlmClient().respondWith("fake-smoke-response");
        }
    }
}
