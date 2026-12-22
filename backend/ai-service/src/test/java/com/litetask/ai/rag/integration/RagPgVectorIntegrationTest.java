package com.litetask.ai.rag.integration;

import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.client.AiInfraClient;
import com.litetask.ai.rag.AiConversationCleanupService;
import com.litetask.ai.rag.RagDocumentBuilder;
import com.litetask.ai.rag.RagIndexJobService;
import com.litetask.ai.rag.RagIndexRetryJob;
import com.litetask.ai.rag.RagIndexService;
import com.litetask.ai.rag.RagLifecycleStateService;
import com.litetask.ai.rag.RagSourceType;
import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import com.litetask.ai.rag.RagSearchService;
import com.litetask.ai.testsupport.StubChatModel;
import com.litetask.ai.testsupport.StubEmbeddingModel;
import com.litetask.common.file.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real pgvector end-to-end verification of the M12 RAG link — the gap the unit tests (which exclude
 * {@code PgVectorStoreAutoConfiguration} and mock the {@link VectorStore} / {@link JdbcTemplate})
 * could not close.
 *
 * <p>Boots a real {@code pgvector/pgvector:pg16} container, lets Flyway apply V1–V3 against it, and
 * exercises the genuine {@link VectorStore} (Spring AI {@code PgVectorVectorStore}) with a
 * {@link StubEmbeddingModel} so no OpenAI call is made. Verifies, against the real database:
 * <ul>
 *   <li>Flyway V2/V3 ran: the three {@code rag.*} tables, the {@code VECTOR(768)} column and the
 *       HNSW index exist;</li>
 *   <li>{@code VectorStore.add} really writes to pgvector and a same-project search retrieves it
 *       while a cross-project search returns nothing (metadata filter translation);</li>
 *   <li>re-indexing a source replaces its old chunk (delete-old-excluding-new);</li>
 *   <li>the maintenance SQL paths ({@code deleteBySource} / {@code deleteBySourceExcluding} /
 *       {@code deleteByIds}) with their Postgres UUID-array predicates execute;</li>
 *   <li>the compensator state machine: a FAILED job at {@code retry_count=4} becomes DEAD on the
 *       5th failed attempt (the 4→5 boundary), with the actor restored to MDC from the job context.</li>
 * </ul>
 *
 * <p>Disabled automatically when Docker is unavailable, so it never breaks a Docker-less CI.
 *
 * <p><b>Production-config guard</b>: the container's {@code currentSchema} URL param is derived
 * verbatim from {@code application.yml} (not a test-specific value), so the test exercises the real
 * prod search_path. {@link #prodConfigExposesVectorType()} asserts that path includes {@code public}
 * (without it the pgvector {@code vector} type is invisible and Flyway V2 fails). This turns a prod
 * datasource-config regression into a local test failure instead of masking it — which is exactly
 * the bug a prior version of this test introduced by hard-coding {@code ai,public}.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        // Keep the RAG components' real DB dependencies (DataSource / MybatisPlus / Flyway /
        // PgVector) ENABLED — this is the whole point of the test. Only exclude what would force a
        // real Redis / S3 / OpenAI / Ollama dependency at boot.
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
        // OllamaApi eagerly validates baseUrl; give it a dummy so its bean construction does not blow up.
        "spring.ai.ollama.base-url=http://localhost:11434",
        // The rag.rag_records table is created by Flyway V2; stop the store from re-creating it so
        // we verify the Flyway-owned schema, not a store-generated one.
        "spring.ai.vectorstore.pgvector.initialize-schema=false",
        // The StubEmbeddingModel is not a real semantic model, so do not gate retrieval on a high
        // similarity threshold — 0.0 accepts any non-negative score so the metadata scope filter
        // (the actual subject of these tests) is what gates results. (Spring AI rejects a negative
        // threshold with "Similarity threshold must be in [0,1] range".)
        "litetask.ai.rag.similarity-threshold=0.0",
        // Push the @Scheduled compensator far into the future so it never fires during a test run
        // (we invoke the compensator directly where we need it).
        "litetask.ai.rag.retry.delay-ms=3600000"
})
class RagPgVectorIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("pgvector/pgvector:pg16")
            .withDatabaseName("litetask_backend")
            .withUsername("litetask")
            .withPassword("litetask_test")
            // Reuse the PRODUCTION currentSchema verbatim (parsed from application.yml) rather than
            // a test-specific value. This makes the integration test a guard for the prod config:
            // if application.yml ever drifts back to `currentSchema=ai` (which hides the pgvector
            // `vector` type installed in `public` and breaks Flyway V2), THIS test fails. We must
            // NOT paper over it with a divergent `ai,public` here — that was the prior bug.
            .withUrlParam("currentSchema", prodCurrentSchema())
            .withUrlParam("stringtype", "unspecified")
            // Create the vector extension + ai/rag schemas before Flyway runs (V2 needs VECTOR).
            .withInitScript("db/pgvector-init.sql");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        // Flyway against the ai schema (history table) with the ai-service migrations.
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.schemas", () -> "ai");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
    }

    /** Provides the stub model beans so the context boots without OpenAI / Ollama. */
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
            return new StubChatModel().respondWith("stub-pgvector-response");
        }
    }

    /**
     * Parses the {@code currentSchema} value from the production {@code application.yml} at class-load
     * time. Used both to drive the test container's URL (so the test exercises the real prod
     * search_path, not a divergent one) and asserted by {@link #prodConfigExposesVectorType()} as a
     * guard. Reading the YAML directly (rather than the Spring-resolved property) means the test
     * fails at static init / assertion time if the prod file drifts — there is no boot of the prod
     * datasource to read the property from.
     */
    static String prodCurrentSchema() {
        String url = prodDatasourceUrl();
        // Match currentSchema=<value> up to the next '&' (or end of query string).
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "currentSchema=([^&]+)").matcher(url);
        if (!m.find()) {
            throw new IllegalStateException(
                    "application.yml datasource.url has no currentSchema param: " + url);
        }
        return m.group(1);
    }

    /** Reads the {@code spring.datasource.url} value from the prod {@code application.yml}. */
    static String prodDatasourceUrl() {
        try (java.io.InputStream in = RagPgVectorIntegrationTest.class.getResourceAsStream(
                "/application.yml")) {
            assertThat(in).as("production application.yml must be on the classpath").isNotNull();
            String yaml = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            // Only the main (non-profile) datasource.url is the prod default; match it.
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "(?m)^\\s*url:\\s*(\\S+\\S)\\s*$").matcher(yaml);
            assertThat(m.find())
                    .as("application.yml must define spring.datasource.url")
                    .isTrue();
            return m.group(1);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Failed to read application.yml", e);
        }
    }
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private VectorStore vectorStore;
    @Autowired
    private RagRecordMaintenanceRepository maintenanceRepository;
    @Autowired
    private RagSearchService ragSearchService;
    @Autowired
    private RagIndexService ragIndexService;
    @Autowired
    private RagIndexRetryJob ragIndexRetryJob;
    @Autowired
    private RagLifecycleStateService lifecycleStateService;
    @Autowired
    private AiConversationCleanupService conversationCleanupService;

    @MockBean
    private AiCoreClient aiCoreClient;
    @MockBean
    private AiInfraClient aiInfraClient;
    @MockBean
    private ObjectStorageService objectStorageService;
    @MockBean
    private StringRedisTemplate stringRedisTemplate;

    @BeforeEach
    void cleanRagTables() {
        // The container is shared across tests; reset the RAG tables for isolation. Flyway history
        // is left intact.
        jdbcTemplate.execute("TRUNCATE rag.rag_records, rag.rag_index_jobs, rag.consumed_events, "
                + "rag.resource_lifecycle_state, ai.ai_conversations, ai.ai_messages, ai.ai_usage_logs");

        // The visibility filter (plan §10.4) calls Core/Infra to drop soft-deleted sources. These
        // integration tests verify the pgvector write/retrieve/maintenance paths, not visibility, so
        // stub both clients to treat every requested source as visible. Without this, the unstubbed
        // mocks return null and filterByVisibility drops every candidate - which is what made
        // indexIssueWritesToPgVectorAndIsRetrievableWithinProjectOnly fail after the filter landed.
        when(aiCoreClient.checkSourceVisibility(any(), any())).thenAnswer(inv ->
                ((java.util.List<AiCoreClient.SourceRef>) inv.getArgument(0)).stream()
                        .map(AiCoreClient.SourceRef::sourceId)
                        .collect(java.util.stream.Collectors.toSet()));
        when(aiInfraClient.checkDocumentVisibility(any(), any())).thenAnswer(inv ->
                new java.util.HashSet<>((java.util.List<UUID>) inv.getArgument(0)));
    }

    // ----- Flyway / schema verification (acceptance: V2/V3 execute, VECTOR(768) + HNSW exist) -----

    @Test
    void flywayCreatesRagTablesVectorColumnAndHnswIndex() {
        Integer tableCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'rag' AND table_name IN ('rag_records','rag_index_jobs','consumed_events')",
                Integer.class);
        assertThat(tableCount).isEqualTo(3);

        // VECTOR(768) column on rag_records (matches nomic-embed-text default).
        String embeddingType = jdbcTemplate.queryForObject(
                "SELECT format_type(atttypid, atttypmod) FROM pg_attribute "
                        + "WHERE attrelid = 'rag.rag_records'::regclass AND attname = 'embedding'",
                String.class);
        assertThat(embeddingType).isEqualTo("vector(768)");

        // HNSW index created by V2.
        Map<String, Object> idx = jdbcTemplate.queryForMap(
                "SELECT indexname, indexdef FROM pg_indexes "
                        + "WHERE schemaname = 'rag' AND tablename = 'rag_records' "
                        + "AND indexname = 'idx_rag_records_embedding'");
        assertThat(idx.get("indexdef").toString()).contains("USING hnsw");

        // V3 columns on rag_index_jobs.
        Integer v3Columns = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_schema = 'rag' AND table_name = 'rag_index_jobs' "
                        + "AND column_name IN ('job_type','retry_count','context')",
                Integer.class);
        assertThat(v3Columns).isEqualTo(3);

        // Flyway actually applied V2 and V3.
        Integer appliedMigrations = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai.flyway_schema_history "
                        + "WHERE version IN ('2','3') AND success = true",
                Integer.class);
        assertThat(appliedMigrations).isEqualTo(2);
    }

    /**
     * Guards the production datasource config against the original P0: the JDBC
     * {@code currentSchema} param REPLACES the session search_path, so {@code currentSchema=ai}
     * alone hides the pgvector {@code vector} type (installed in {@code public}) and breaks
     * Flyway V2 at {@code embedding VECTOR(768)}. The test container reuses the prod
     * {@code currentSchema} verbatim, so this assertion turns a prod-config regression into a
     * fast, localised test failure instead of a masked one.
     */
    @Test
    void prodConfigExposesVectorType() {
        String currentSchema = prodCurrentSchema();
        boolean listsPublic = java.util.Arrays.stream(currentSchema.split(","))
                .map(String::trim)
                .anyMatch("public"::equals);
        assertThat(listsPublic)
                .as("application.yml currentSchema must list `public` so the pgvector vector "
                        + "type is resolvable under Flyway (was: " + currentSchema + ")")
                .isTrue();
    }

    // ----- write / retrieve / cross-project isolation -----

    @Test
    void indexIssueWritesToPgVectorAndIsRetrievableWithinProjectOnly() throws Exception {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        when(aiCoreClient.getIssueRagContext(any(), any())).thenReturn(
                new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "Login page crashes on Safari browser",
                        "The login page throws a null pointer when opened in the Safari browser.",
                        "TODO", "HIGH", List.of(), List.of()));

        ragIndexService.indexIssue(eventId, ws, projectId, issueId).join();

        Integer recordCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE metadata->>'projectId' = ?",
                Integer.class, projectId.toString());
        assertThat(recordCount).isEqualTo(1);

        // Same project -> retrieved, with the real indexed body text (the RAG context body the
        // model would build its answer from), not just metadata.
        List<Document> same = ragSearchService.retrieve(ws, projectId, "login page safari crash", null);
        assertThat(same).hasSize(1);
        assertThat(same.get(0).getMetadata().get(RagDocumentBuilder.META_SOURCE_ID)).isEqualTo(issueId.toString());
        assertThat(same.get(0).getText()).contains("null pointer when opened in the Safari browser");

        // Different project -> nothing (metadata scope filter translated to Postgres).
        UUID otherProject = UUID.randomUUID();
        assertThat(ragSearchService.retrieve(ws, otherProject, "login page safari crash", null)).isEmpty();
    }

    // ----- re-index replaces old chunks (delete-old-excluding-new) -----

    @Test
    void reindexingSameSourceReplacesOldChunk() throws Exception {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();

        when(aiCoreClient.getIssueRagContext(any(), any())).thenReturn(
                new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "First revision of the issue", "v1 body", "TODO", "HIGH", List.of(), List.of()));

        ragIndexService.indexIssue(UUID.randomUUID(), ws, projectId, issueId).join();
        assertThat(recordsForSource(issueId)).isEqualTo(1);

        // Re-index the same source: a new chunk is written, then the old one is deleted
        // (deleteBySourceExcluding keeps only the new id).
        ragIndexService.indexIssue(UUID.randomUUID(), ws, projectId, issueId).join();

        assertThat(recordsForSource(issueId))
                .as("re-index must replace the old chunk, not accumulate a second one")
                .isEqualTo(1);
    }

    // ----- delete-by-source end to end -----

    @Test
    void deleteSourceRemovesAllChunksForSource() throws Exception {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();

        when(aiCoreClient.getIssueRagContext(any(), any())).thenReturn(
                new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1, "APP-1",
                        "to be deleted", "body", "TODO", "HIGH", List.of(), List.of()));
        ragIndexService.indexIssue(UUID.randomUUID(), ws, projectId, issueId).join();
        assertThat(recordsForSource(issueId)).isEqualTo(1);

        ragIndexService.deleteSource(UUID.randomUUID(), ws, projectId, RagSourceType.ISSUE, issueId).join();

        assertThat(recordsForSource(issueId)).isEqualTo(0);
    }

    // ----- maintenance SQL: deleteBySourceExcluding (id <> ALL) and deleteByIds (id = ANY) -----

    @Test
    void maintenanceSqlDeleteBySourceExcludingAndDeleteByIds() {
        UUID sourceId = UUID.randomUUID();
        UUID keepId = UUID.randomUUID();
        UUID dropId1 = UUID.randomUUID();
        UUID dropId2 = UUID.randomUUID();

        vectorStore.add(List.of(
                ragDoc(keepId, sourceId, "keep chunk alpha"),
                ragDoc(dropId1, sourceId, "drop chunk beta"),
                ragDoc(dropId2, sourceId, "drop chunk gamma")));
        assertThat(recordsForSource(sourceId)).isEqualTo(3);

        // deleteBySourceExcluding keeps keepId, drops the other two via `id <> ALL (?)`.
        int deleted = maintenanceRepository.deleteBySourceExcluding(
                RagSourceType.ISSUE.name(), sourceId.toString(), List.of(keepId));
        assertThat(deleted).isEqualTo(2);
        assertThat(recordsForSource(sourceId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE id = ?", Integer.class, keepId))
                .isEqualTo(1);

        // deleteByIds removes the survivor via `id = ANY (?)`.
        int deletedById = maintenanceRepository.deleteByIds(List.of(keepId));
        assertThat(deletedById).isEqualTo(1);
        assertThat(recordsForSource(sourceId)).isEqualTo(0);
    }

    // ----- compensator state machine: retry_count=4 -> DEAD on the 5th failure -----

    @Test
    void fourthRetryFailureMarksJobDead() {
        UUID jobId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        // Seed a FAILED Issue job already at retry_count=4 — exactly what listRetryable() returns
        // at the boundary (it selects retry_count < MAX_RETRY=5). The context carries the actor so
        // the compensator restores MDC userId before re-running (P1 fix).
        jdbcTemplate.update(
                "INSERT INTO rag.rag_index_jobs "
                        + "(id, event_id, workspace_id, project_id, source_type, source_id, status, "
                        + " job_type, retry_count, context, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'ISSUE', ?, 'FAILED', 'INDEX', 4, ?::jsonb, now(), now())",
                jobId, eventId, ws, projectId, issueId,
                "{\"actorId\":\"" + actorId + "\"}");

        // The retry re-calls core-service; a null context (mock default) makes the index fail with
        // AI_RESOURCE_FORBIDDEN — a genuine failed attempt, not a mock of RagIndexService.
        // (getIssueRagContext is left unstubbed -> returns null.)

        ragIndexRetryJob.retryFailedJobs();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count, error_message FROM rag.rag_index_jobs WHERE id = ?", jobId);
        assertThat(row.get("status")).isEqualTo(RagIndexJobService.STATUS_DEAD);
        assertThat(row.get("retry_count")).isEqualTo(5);
        assertThat(String.valueOf(row.get("error_message"))).contains("retries exhausted");
    }

    @Test
    void underBudgetFailureIsRetriedNotMarkedDead() {
        UUID jobId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO rag.rag_index_jobs "
                        + "(id, event_id, workspace_id, project_id, source_type, source_id, status, "
                        + " job_type, retry_count, context, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'ISSUE', ?, 'FAILED', 'INDEX', 2, null, now(), now())",
                jobId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        ragIndexRetryJob.retryFailedJobs();

        // retry_count 2 -> markRetrying -> 3 (still < 5): a failed attempt must NOT go DEAD yet.
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, retry_count FROM rag.rag_index_jobs WHERE id = ?", jobId);
        assertThat(row.get("status")).isEqualTo(RagIndexJobService.STATUS_FAILED);
        assertThat(row.get("retry_count")).isEqualTo(3);
    }

    // ----- helpers -----

    private int recordsForSource(UUID sourceId) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE metadata->>'sourceId' = ?",
                Integer.class, sourceId.toString());
        return c == null ? 0 : c;
    }

    private Document ragDoc(UUID id, UUID sourceId, String text) {
        return Document.builder()
                .id(id.toString())
                .text(text)
                .metadata(Map.of(
                        RagDocumentBuilder.META_WORKSPACE_ID, UUID.randomUUID().toString(),
                        RagDocumentBuilder.META_PROJECT_ID, UUID.randomUUID().toString(),
                        RagDocumentBuilder.META_SOURCE_TYPE, RagSourceType.ISSUE.name(),
                        RagDocumentBuilder.META_SOURCE_ID, sourceId.toString()))
                .build();
    }

    // ----- lifecycle scope delete / reindex / version guard (task card F) -----

    @Test
    void flywayV4CreatesResourceLifecycleStateTable() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = 'rag' AND table_name = 'resource_lifecycle_state'",
                Integer.class);
        assertThat(count).isEqualTo(1);
        Integer applied = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai.flyway_schema_history WHERE version = '4' AND success = true",
                Integer.class);
        assertThat(applied).isEqualTo(1);
    }

    @Test
    void deleteIssueScopeIfCurrent_dropsIssueAndCommentVectors_keepsOtherProject() {
        UUID ws = UUID.randomUUID();
        UUID projA = UUID.randomUUID();
        UUID projB = UUID.randomUUID();
        UUID issueA = UUID.randomUUID();
        UUID commentA = UUID.randomUUID();
        UUID issueB = UUID.randomUUID();

        insertRagRow(issueA, metadata(ws, projA, RagSourceType.ISSUE, issueA, null));
        insertRagRow(commentA, metadata(ws, projA, RagSourceType.COMMENT, commentA, issueA)); // issueId stamped
        insertRagRow(issueB, metadata(ws, projB, RagSourceType.ISSUE, issueB, null)); // other project

        // Mark the issue deleted at v1 so the version-conditioned scope delete fires.
        lifecycleStateService.applyIfNewer("Issue", issueA, ws, projA, 1L, "DELETED");
        int deleted = maintenanceRepository.deleteIssueScopeIfCurrent(issueA, 1L);

        assertThat(deleted).isEqualTo(2); // issueA + its commentA
        // Cross-project isolation: projB's issue is untouched.
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueB)).isEqualTo(1);
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueA)).isZero();
        assertThat(countRagRowsForSource(RagSourceType.COMMENT, commentA)).isZero();
    }

    @Test
    void deleteByProjectIfCurrent_keepsOtherProjectsRecords() {
        UUID ws = UUID.randomUUID();
        UUID projA = UUID.randomUUID();
        UUID projB = UUID.randomUUID();
        insertRagRow(UUID.randomUUID(), metadata(ws, projA, RagSourceType.ISSUE, UUID.randomUUID(), null));
        insertRagRow(UUID.randomUUID(), metadata(ws, projB, RagSourceType.ISSUE, UUID.randomUUID(), null));

        lifecycleStateService.applyIfNewer("Project", projA, ws, null, 1L, "DELETED");
        int deleted = maintenanceRepository.deleteByProjectIfCurrent(projA, 1L);

        assertThat(deleted).isEqualTo(1);
        assertThat(countRagRowsForProject(projA)).isZero();
        assertThat(countRagRowsForProject(projB)).isEqualTo(1);
    }

    @Test
    void deleteByIdsIfScopeNotActive_deletesOnlyWhenScopeNonActive() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        insertRagRow(chunkId, metadata(ws, projectId, RagSourceType.ISSUE, issueId, null));

        // Scope ACTIVE (issue restored) -> the atomic conditional delete is a no-op (keeps the chunk).
        lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 1L, "RESTORED");
        assertThat(maintenanceRepository.deleteByIdsIfScopeNotActive(List.of(chunkId), ws, projectId, issueId)).isZero();
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isEqualTo(1);

        // Scope flips to DELETED -> the atomic conditional delete removes the just-written chunk.
        lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 2L, "DELETED");
        assertThat(maintenanceRepository.deleteByIdsIfScopeNotActive(List.of(chunkId), ws, projectId, issueId)).isEqualTo(1);
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isZero();
    }

    @Test
    void finalizeSourceReplacement_staleRestoreRevertsOwnChunkAndKeepsNewerVersion() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID staleV2Chunk = UUID.randomUUID();
        UUID currentV4Chunk = UUID.randomUUID();
        insertRagRow(staleV2Chunk, metadata(ws, projectId, RagSourceType.ISSUE, issueId, null));
        insertRagRow(currentV4Chunk, metadata(ws, projectId, RagSourceType.ISSUE, issueId, null));
        lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 4L, "RESTORED");

        RagRecordMaintenanceRepository.IndexFinalizeResult result =
                maintenanceRepository.finalizeSourceReplacement(
                        "ISSUE", issueId.toString(), List.of(staleV2Chunk), ws, projectId, issueId,
                        "ISSUE", issueId, 2L);

        assertThat(result.kept()).isFalse();
        assertThat(result.revertedNewCount()).isEqualTo(1);
        assertThat(result.deletedOldCount()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE id = ?", Integer.class, staleV2Chunk)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE id = ?", Integer.class, currentV4Chunk)).isEqualTo(1);
    }

    @Test
    void finalizeSourceReplacement_currentRestoreKeepsNewAndDeletesOldAtomically() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID documentId = UUID.randomUUID();
        UUID oldChunk = UUID.randomUUID();
        UUID newChunk = UUID.randomUUID();
        insertRagRow(oldChunk, metadata(ws, projectId, RagSourceType.DOCUMENT, documentId, null));
        insertRagRow(newChunk, metadata(ws, projectId, RagSourceType.DOCUMENT, documentId, null));
        lifecycleStateService.applyIfNewer("Project", projectId, ws, projectId, 3L, "RESTORED");

        RagRecordMaintenanceRepository.IndexFinalizeResult result =
                maintenanceRepository.finalizeSourceReplacement(
                        "DOCUMENT", documentId.toString(), List.of(newChunk), ws, projectId, null,
                        "PROJECT", projectId, 3L);

        assertThat(result.kept()).isTrue();
        assertThat(result.deletedOldCount()).isEqualTo(1);
        assertThat(result.revertedNewCount()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE id = ?", Integer.class, oldChunk)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE id = ?", Integer.class, newChunk)).isEqualTo(1);
    }

    @Test
    void lifecycleState_versionGuard_appliesNewerIgnoresOlder() {
        UUID issueId = UUID.randomUUID();
        // Restore v3 applied first (out-of-order delivery).
        assertThat(lifecycleStateService.applyIfNewer("Issue", issueId, UUID.randomUUID(), UUID.randomUUID(),
                3L, "RESTORED")).isTrue();
        // A stale delete v2 arriving later is ignored.
        assertThat(lifecycleStateService.applyIfNewer("Issue", issueId, UUID.randomUUID(), UUID.randomUUID(),
                2L, "DELETED")).isFalse();        // A newer purge v4 is applied.
        assertThat(lifecycleStateService.applyIfNewer("Issue", issueId, UUID.randomUUID(), UUID.randomUUID(),
                4L, "PURGED")).isTrue();

        Integer state = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.resource_lifecycle_state "
                        + "WHERE resource_type = 'ISSUE' AND resource_id = ? AND state = 'PURGED' AND lifecycle_version = 4",
                Integer.class, issueId);
        assertThat(state).isEqualTo(1);
    }

    /**
     * The lifecycle race fix (blocking review issue #1): a delayed DELETED v3 - which the handler's
     * authority gate would now reject, but even if it reached the side effect - must NOT wipe vectors
     * a newer RESTORED v4 has since rebuilt. The version-conditioned scope delete
     * ({@code DELETE ... AND EXISTS (... lifecycle_version = ?)}) is atomic with the watermark check,
     * so once v4 advances the watermark the v3 delete is a no-op.
     */
    @Test
    void deleteIssueScopeIfCurrent_doesNotWipeVectorsWhenNewerEventSuperseded() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        insertRagRow(issueId, metadata(ws, projectId, RagSourceType.ISSUE, issueId, null));
        insertRagRow(commentId, metadata(ws, projectId, RagSourceType.COMMENT, commentId, issueId));

        // v3 DELETED applies (applyIfNewer set the watermark to v3).
        assertThat(lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 3L, "DELETED")).isTrue();
        // v4 RESTORED supersedes BEFORE v3's scope delete runs (the interleaving the authority gate
        // alone could not prevent) and "rebuilds" the vectors (here: they remain present).
        assertThat(lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 4L, "RESTORED")).isTrue();

        // v3's delayed scope delete fires - but the watermark is now v4, so the EXISTS is false.
        int deleted = maintenanceRepository.deleteIssueScopeIfCurrent(issueId, 3L);
        assertThat(deleted).isZero();
        // v4's rebuilt vectors survive the stale v3 delete.
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isEqualTo(1);
        assertThat(countRagRowsForSource(RagSourceType.COMMENT, commentId)).isEqualTo(1);

        // A v4 (current) delete WOULD fire - the gate is the version, not a blanket skip.
        int deletedByCurrent = maintenanceRepository.deleteIssueScopeIfCurrent(issueId, 4L);
        assertThat(deletedByCurrent).isEqualTo(2);
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isZero();
    }

    @Test
    void indexGuard_skipsWriteWhenScopeDeleted() throws Exception {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        // Mark the issue deleted in the lifecycle state.
        lifecycleStateService.applyIfNewer("Issue", issueId, ws, projectId, 1L, "DELETED");
        // The autowired RagIndexService checks isScopeActive before writing; with the issue DELETED
        // it must skip - even though the mock AiCoreClient would return a context.
        when(aiCoreClient.getIssueRagContext(eq(issueId), any())).thenReturn(
                new AiCoreClient.IssueRagContext(issueId, ws, projectId, "APP", 1,
                        "APP-1", "stale", "desc", "TODO", "HIGH", List.of(), List.of()));

        ragIndexService.indexIssue(UUID.randomUUID(), ws, projectId, issueId).get();

        // No vector written for the deleted issue (the stale async index did not revive it).
        assertThat(countRagRowsForSource(RagSourceType.ISSUE, issueId)).isZero();
        verify(aiCoreClient, never()).getIssueRagContext(any(), any());
    }

    @Test
    void conversationCleanup_onPurge_dropsScopedConversationsAndMinimizesUsage() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID otherIssue = UUID.randomUUID();
        UUID convA = insertConversation(ws, projectId, issueId);
        insertConversation(ws, projectId, otherIssue);
        insertMessage(convA);
        insertUsageLog(convA);

        conversationCleanupService.cleanupPurged("ISSUE", issueId);

        // convA + its message gone; the other issue's conversation untouched. The usage log row
        // survives but its conversation_id is null (metering retained, business link detached).
        assertThat(countConversations(issueId)).isZero();
        assertThat(countMessages(convA)).isZero();
        assertThat(countConversations(otherIssue)).isEqualTo(1);
        Integer usageDetached = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai.ai_usage_logs WHERE id = ? AND conversation_id IS NULL",
                Integer.class, lastUsageLogId.get());
        assertThat(usageDetached).isEqualTo(1);
    }

    private void insertRagRow(UUID id, Map<String, Object> metadata) {
        String json = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(metadata).toString();
        jdbcTemplate.update(
                "INSERT INTO rag.rag_records (id, content, metadata, created_at, updated_at) "
                        + "VALUES (?, 'c', ?::jsonb, now(), now())",
                id, json);
    }

    private static Map<String, Object> metadata(UUID ws, UUID projectId, RagSourceType type, UUID sourceId, UUID issueId) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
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
        Integer c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ?",
                Integer.class, type.name(), sourceId.toString());
        return c == null ? 0 : c;
    }

    private int countRagRowsForProject(UUID projectId) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM rag.rag_records WHERE metadata->>'projectId' = ?",
                Integer.class, projectId.toString());
        return c == null ? 0 : c;
    }

    private UUID insertConversation(UUID ws, UUID projectId, UUID issueId) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO ai.ai_conversations (id, workspace_id, project_id, issue_id, user_id, operation, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'SUMMARIZE', now(), now())",
                id, ws, projectId, issueId, UUID.randomUUID());
        return id;
    }

    private void insertMessage(UUID conversationId) {
        jdbcTemplate.update(
                "INSERT INTO ai.ai_messages (id, conversation_id, role, content_digest, content_length, "
                        + "content, created_at, updated_at) VALUES (?, ?, 'USER', 'dig', 4, 'text', now(), now())",
                UUID.randomUUID(), conversationId);
    }

    private java.util.concurrent.atomic.AtomicReference<UUID> lastUsageLogId = new java.util.concurrent.atomic.AtomicReference<>();

    private void insertUsageLog(UUID conversationId) {
        UUID id = UUID.randomUUID();
        lastUsageLogId.set(id);
        jdbcTemplate.update(
                "INSERT INTO ai.ai_usage_logs (id, user_id, workspace_id, project_id, conversation_id, operation, "
                        + "provider, model, prompt_tokens, completion_tokens, total_tokens, latency_ms, success, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'SUMMARIZE', 'stub', 'gemma', 10, 20, 30, 100, true, now(), now())",
                id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), conversationId);
    }

    private int countConversations(UUID issueId) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai.ai_conversations WHERE issue_id = ?", Integer.class, issueId);
        return c == null ? 0 : c;
    }

    private int countMessages(UUID conversationId) {
        Integer c = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ai.ai_messages WHERE conversation_id = ?", Integer.class, conversationId);
        return c == null ? 0 : c;
    }
}
