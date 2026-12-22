package com.litetask.ai.rag.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.rag.RagSourceType;
import com.litetask.ai.rag.RagDocumentBuilder;
import com.litetask.ai.rag.mq.RagMqConstants;
import com.litetask.ai.testsupport.StubChatModel;
import com.litetask.ai.testsupport.StubEmbeddingModel;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.file.ObjectStorageService;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * AI-service broker integration test for the retention RAG chain: a synthetic lifecycle event is
 * consumed by {@link com.litetask.ai.rag.mq.RagIndexConsumer} over a real RabbitMQ broker, routed
 * to {@link com.litetask.ai.rag.RagLifecycleHandler}, and removes the issue's vectors from a real
 * pgvector database.
 *
 * <p>This intentionally does not claim task-card-G cross-service coverage: it starts only AI
 * Service and does not exercise Gateway authentication, Core Outbox, Infra/S3, restore, purge, or
 * retry recovery. Those acceptance paths live in {@code retention-e2e}'s
 * {@code RetentionCrossServiceE2eIT}. Here the broker is real, the bindings are declared by
 * {@code RagRabbitConfig}, and the genuine consumer is the component under test.
 *
 * <p>Disabled automatically when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        // Keep DataSource / MyBatis-Plus / Flyway / PgVector / RabbitMQ ENABLED. Exclude only what
        // would force a real Redis / S3 / OpenAI / Ollama dependency at boot. RabbitMQ is intentionally
        // NOT excluded - the real consumer is the subject of this test.
        "spring.autoconfigure.exclude=" +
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
                "org.springframework.ai.model.ollama.autoconfigure.OllamaEmbeddingAutoConfiguration",
        "spring.ai.ollama.base-url=http://localhost:11434",
        "spring.ai.vectorstore.pgvector.initialize-schema=false",
        "litetask.ai.rag.similarity-threshold=0.0",
        "litetask.ai.rag.retry.delay-ms=3600000",
        // Use the broker's default guest account / default vhost (the Testcontainers image has no
        // litetask vhost/user); the producer and consumer both read these overrides.
        "spring.rabbitmq.username=guest",
        "spring.rabbitmq.password=guest",
        "spring.rabbitmq.virtual-host=/"
})
class RagLifecycleMqE2eIT {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg16")
            .withDatabaseName("litetask_backend")
            .withUsername("litetask")
            .withPassword("litetask_test")
            .withUrlParam("currentSchema", "ai,public")
            .withUrlParam("stringtype", "unspecified")
            .withInitScript("db/pgvector-init.sql");

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.schemas", () -> "ai");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getAmqpPort);
    }

    /** Stub model beans so the context boots without OpenAI / Ollama. */
    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        public EmbeddingModel embeddingModel() {
            return new StubEmbeddingModel();
        }

        @Bean
        @Primary
        public ChatModel chatModel() {
            return new StubChatModel().respondWith("stub-e2e-response");
        }
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private RabbitTemplate rabbitTemplate;
    @Autowired private RabbitListenerEndpointRegistry endpointRegistry;
    @Autowired private ObjectMapper objectMapper;

    // Redis + S3 are excluded (see spring.autoconfigure.exclude); provide no-op mocks so the
    // quota service and the document-extraction path can wire up. The lifecycle DELETED path under
    // test touches neither.
    @MockBean private StringRedisTemplate stringRedisTemplate;
    @MockBean private ObjectStorageService objectStorageService;

    @Test
    void issueDeletedEvent_consumedViaRealBroker_dropsRagVectors() throws Exception {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        // Seed an existing RAG vector for the issue (simulating a prior index).
        insertRagRow(issueId, metadata(ws, projectId, RagSourceType.ISSUE, issueId, null));
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isEqualTo(1);

        // Wait for the lifecycle listener container to be running and its queue/exchange/binding
        // declared on the real broker, so the published message is retained (not lost to an
        // undeclared exchange).
        await().atMost(Duration.ofSeconds(30))
                .until(() -> endpointRegistry.getListenerContainers().stream()
                        .allMatch(c -> c.isRunning()));

        // Publish an issue.deleted lifecycle event to work.event.exchange (the contract core's
        // Outbox delivers). The consumer parses the envelope, applies the version watermark, and
        // runs the version-conditioned Issue scope delete.
        UUID eventId = UUID.randomUUID();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("resourceType", "Issue");
        payload.put("operation", "DELETED");
        payload.put("lifecycleVersion", 1);
        payload.put("resourceId", issueId);
        payload.put("workspaceId", ws);
        payload.put("projectId", projectId);
        payload.put("actorId", UUID.randomUUID());
        EventEnvelope<Map<String, Object>> envelope =
                new EventEnvelope<>(eventId, RagMqConstants.ISSUE_DELETED, LocalDateTime.now(), payload);
        byte[] body = objectMapper.writeValueAsBytes(envelope);
        rabbitTemplate.send(RagMqConstants.WORK_EVENT_EXCHANGE, RagMqConstants.ISSUE_DELETED,
                new Message(body));

        // The consumer (real broker) eventually drops the issue's vector via the scope delete.
        Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isZero());
    }

    private void insertRagRow(UUID id, Map<String, Object> metadata) {
        String json = objectMapper.valueToTree(metadata).toString();
        jdbcTemplate.update(
                "INSERT INTO rag.rag_records (id, content, metadata, created_at, updated_at) "
                        + "VALUES (?, 'c', ?::jsonb, now(), now())",
                id, json);
    }

    private static Map<String, Object> metadata(UUID ws, UUID projectId, RagSourceType type,
                                                UUID sourceId, UUID issueId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(RagDocumentBuilder.META_WORKSPACE_ID, ws.toString());
        m.put(RagDocumentBuilder.META_PROJECT_ID, projectId.toString());
        m.put(RagDocumentBuilder.META_SOURCE_TYPE, type.name());
        m.put(RagDocumentBuilder.META_SOURCE_ID, sourceId.toString());
        if (issueId != null) {
            m.put(RagDocumentBuilder.META_ISSUE_ID, issueId.toString());
        }
        return m;
    }

    private int countRagRowsForSource(RagSourceType type, UUID sourceId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ?",
                Integer.class, type.name(), sourceId.toString());
        return count == null ? 0 : count;
    }
}
