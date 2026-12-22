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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies that the OpenAPI document published by ai-service actually documents every M10
 * AI endpoint and the full set of error responses (400 / 403 / 404 / 429 / 502 / 504).
 * <p>
 * We do not just hit {@code /v3/api-docs} for a 200; we assert the document contains the
 * paths and the response codes the public contract promises.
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
@Import({AiOpenApiContractTest.TestBeans.class, RagTestSupport.class})
class AiOpenApiContractTest {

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
    void openApiDocumentsAllAiEndpoints() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body).isNotNull();

        // Five M10 endpoints
        assertThat(body).contains("/api/v1/ai/assist");
        assertThat(body).contains("/api/v1/ai/issues/generate");
        assertThat(body).contains("/api/v1/ai/issues/{issueId}/breakdown");
        assertThat(body).contains("/api/v1/ai/issues/{issueId}/summarize");
        assertThat(body).contains("/api/v1/ai/projects/{projectId}/weekly-report");
        // M11 SSE streaming endpoint
        assertThat(body).contains("/api/v1/ai/assist/stream");
        // text/event-stream content type must be advertised on the streaming endpoint.
        assertThat(body).contains("text/event-stream");
        // M11: each SSE event payload must have its own component schema so codegen tools
        // can reference them by name without parsing a multi-line example.
        assertThat(body).contains("\"SseMetadataPayload\"");
        assertThat(body).contains("\"SseDeltaPayload\"");
        assertThat(body).contains("\"SseDonePayload\"");
        assertThat(body).contains("\"SseErrorPayload\"");

        // Standard error responses required by the M10 acceptance criteria
        assertThat(body).contains("\"400\"");
        assertThat(body).contains("\"403\"");
        assertThat(body).contains("\"404\"");
        assertThat(body).contains("\"429\"");
        assertThat(body).contains("\"502\"");
        assertThat(body).contains("\"504\"");

        // Request DTO @Schema names should appear (controller declares request body schemas
        // via the typed @RequestBody parameter so springdoc adds them to components/schemas).
        assertThat(body).contains("AssistRequest");
        assertThat(body).contains("GenerateIssuesRequest");
        assertThat(body).contains("BreakdownIssueRequest");
        assertThat(body).contains("SummarizeIssueRequest");
        assertThat(body).contains("WeeklyReportRequest");

        // Standard response envelope schema is registered via @Content(schema=ApiResponse).
        assertThat(body).contains("\"ApiResponse\"");

        // The success 200 responses must declare the ApiResponse envelope schema (not just
        // a bare DTO) so clients can rely on the { code, message, data, traceId } shape.
        assertThat(body).contains("\"$ref\":\"#/components/schemas/ApiResponse\"");

        // Each endpoint must publish at least one example payload.
        assertThat(body).contains("\"How do I configure flyway");
        assertThat(body).contains("\"Build a login flow");
        assertThat(body).contains("\"focus on backend tasks\"");

        // ---- M12 RAG endpoints + schemas ----
        assertThat(body).contains("/api/v1/ai/projects/{projectId}/ask");
        assertThat(body).contains("/api/v1/ai/projects/{projectId}/rag/reindex");
        // The ask response example carries answer + sources, and sources expose the documented
        // fields (sourceType / sourceId / chunkIndex / title / score).
        assertThat(body).contains("\"sources\"");
        assertThat(body).contains("sourceType");
        assertThat(body).contains("chunkIndex");
        assertThat(body).contains("score");
        // The no-evidence canned answer example is published.
        assertThat(body).contains("当前项目资料中没有找到依据");
        // The reindex response example carries the project-scoped summary.
        assertThat(body).contains("reindexed");
        // RAG examples must NOT leak full content — never document full text / vectors.
        assertThat(body).doesNotContain("embedding");
        // The RAG ask request example carries the question, but never a full document/chunk.
        assertThat(body).contains("\"question\"");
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
