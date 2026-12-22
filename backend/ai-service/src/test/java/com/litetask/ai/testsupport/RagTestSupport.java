package com.litetask.ai.testsupport;

import com.litetask.ai.rag.infrastructure.RagConsumedEventMapper;
import com.litetask.ai.rag.infrastructure.RagIndexJobMapper;
import com.litetask.ai.rag.infrastructure.RagLifecycleStateMapper;
import com.litetask.common.file.ObjectStorageService;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.mockito.Mockito.mock;

/**
 * Shared test infrastructure for the ai-service {@code @SpringBootTest} contexts that exclude
 * the DataSource / MybatisPlus / Spring-AI-embedding auto-configurations.
 *
 * <p>Those exclusions leave the RAG components ({@code RagIndexService}, {@code RagSearchService},
 * {@code RagAskService}, {@code RagReindexService}, {@code RagRecordMaintenanceRepository},
 * {@code RagIndexJobService}, {@code RagConsumedEventService}, {@code RagIndexConsumer}) without
 * their {@link VectorStore} / {@link EmbeddingModel} / {@link JdbcTemplate} / mapper /
 * {@link ObjectStorageService} dependencies. This config wires them with an in-memory
 * {@link InMemoryVectorStore} + {@link StubEmbeddingModel} and Mockito stubs so the application
 * context still boots without a database or object store.
 *
 * <p>Import this from a test's {@code @Import(...)} (in addition to its own {@code @TestConfiguration}).
 */
@TestConfiguration
public class RagTestSupport {

    @Bean
    @Primary
    public StubEmbeddingModel stubEmbeddingModel() {
        return new StubEmbeddingModel();
    }

    @Bean
    @Primary
    public EmbeddingModel embeddingModel(StubEmbeddingModel stub) {
        return stub;
    }

    @Bean
    @Primary
    public VectorStore vectorStore(StubEmbeddingModel stub) {
        return new InMemoryVectorStore(stub);
    }

    @Bean
    @Primary
    public JdbcTemplate jdbcTemplate() {
        return mock(JdbcTemplate.class);
    }

    @Bean
    @Primary
    public RagIndexJobMapper ragIndexJobMapper() {
        return mock(RagIndexJobMapper.class);
    }

    @Bean
    @Primary
    public RagConsumedEventMapper ragConsumedEventMapper() {
        return mock(RagConsumedEventMapper.class);
    }

    @Bean
    @Primary
    public RagLifecycleStateMapper ragLifecycleStateMapper() {
        return mock(RagLifecycleStateMapper.class);
    }

    @Bean
    @Primary
    public ObjectStorageService objectStorageService() {
        return mock(ObjectStorageService.class);
    }
}
