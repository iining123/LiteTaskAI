package com.litetask.ai.rag;

import com.litetask.ai.config.AiExecutorConfig;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository;
import com.litetask.ai.testsupport.InMemoryVectorStore;
import com.litetask.ai.testsupport.StubEmbeddingModel;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.file.ObjectStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that traceId / eventId set on the MQ-consumer thread propagate into the async RAG
 * indexing task (and its embedding batch fan-out) via the {@code MdcTaskDecorator} on the
 * ai-rag / ai-embedding executors. This is the M12 requirement that "MQ 消费到异步索引全过程
 * traceId 不丢失".
 */
class RagMdcPropagationTest {

    private ThreadPoolTaskExecutor ragExecutor;
    private ThreadPoolTaskExecutor embeddingExecutor;
    private final String traceId = "trace-rag-" + UUID.randomUUID();
    private final String eventId = "evt-" + UUID.randomUUID();

    @BeforeEach
    void setUp() {
        ragExecutor = new AiExecutorConfig().aiRagExecutor();
        embeddingExecutor = new AiExecutorConfig().aiEmbeddingExecutor();
    }

    @AfterEach
    void tearDown() {
        ragExecutor.shutdown();
        embeddingExecutor.shutdown();
    }

    @Test
    void indexIssueAsyncPreservesTraceIdAndEventId() throws Exception {
        UUID issueId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();

        AiCoreClient aiCoreClient = mock(AiCoreClient.class);
        when(aiCoreClient.getIssueRagContext(issueId, null)).thenReturn(
                new AiCoreClient.IssueRagContext(issueId, workspaceId, projectId, "APP", 1,
                        "APP-1", "实现登录接口", "email + password", "TODO", "HIGH",
                        java.util.List.of("Adam"), java.util.List.of("backend")));

        // Capture MDC from inside the async indexing task.
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> capturedTrace = new AtomicReference<>();
        AtomicReference<String> capturedEvent = new AtomicReference<>();

        VectorStore vectorStore = new InMemoryVectorStore(new StubEmbeddingModel()) {
            @Override
            public void add(java.util.List<org.springframework.ai.document.Document> documents) {
                capturedTrace.set(MDC.get("traceId"));
                capturedEvent.set(MDC.get("eventId"));
                super.add(documents);
                latch.countDown();
            }
        };

        RagIndexService service = buildService(aiCoreClient, vectorStore);

        // Simulate the MQ-consumer thread having the MDC set by the common-mq advice chain.
        MDC.put("traceId", traceId);
        MDC.put("eventId", eventId);
        try {
            service.indexIssue(UUID.fromString(eventId.replace("evt-", "")), workspaceId, projectId, issueId);
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            MDC.clear();
        }

        assertThat(capturedTrace.get()).isEqualTo(traceId);
        assertThat(capturedEvent.get()).isEqualTo(eventId);
    }

    private RagIndexService buildService(AiCoreClient aiCoreClient, VectorStore vectorStore) {
        RagDocumentBuilder builder = new RagDocumentBuilder();
        RagTextSplitter splitter = new RagTextSplitter(new RagProperties());
        RagDocumentExtractor extractor = new RagDocumentExtractor();
        RagRecordMaintenanceRepository maintenance = mock(RagRecordMaintenanceRepository.class);
        when(maintenance.finalizeSourceReplacement(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any()))
                .thenReturn(new RagRecordMaintenanceRepository.IndexFinalizeResult(true, 0, 0));
        RagIndexJobService jobService = mock(RagIndexJobService.class);
        when(jobService.start(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(UUID.randomUUID());
        RagIndexLogger logger = new RagIndexLogger();
        ObjectStorageService storage = mock(ObjectStorageService.class);
        com.litetask.ai.rag.mq.AiRagEventPublisher eventPublisher =
                mock(com.litetask.ai.rag.mq.AiRagEventPublisher.class);
        com.fasterxml.jackson.databind.ObjectMapper objectMapper =
                new com.fasterxml.jackson.databind.ObjectMapper();
        RagLifecycleStateService lifecycleStateService = mock(RagLifecycleStateService.class);
        when(lifecycleStateService.isScopeActive(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(true);
        return new RagIndexService(aiCoreClient, vectorStore, builder, splitter, extractor,
                maintenance, jobService, logger, storage, new RagProperties(), new ModelProperties(),
                ragExecutor, embeddingExecutor, eventPublisher, objectMapper, lifecycleStateService);
    }
}
