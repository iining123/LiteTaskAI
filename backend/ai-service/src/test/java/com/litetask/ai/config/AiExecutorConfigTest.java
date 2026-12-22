package com.litetask.ai.config;

import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiExecutorConfigTest {

    private final AiExecutorConfig config = new AiExecutorConfig();

    /**
     * Verifies that all three ai-service executors propagate the MDC traceId/userId
     * via the {@link com.litetask.common.core.thread.MdcTaskDecorator} so structured
     * AI invocation logs always carry the request trace.
     */
    @Test
    void aiCallExecutorPropagatesMdc() throws Exception {
        assertExecutorPropagates(config.aiCallExecutor());
    }

    @Test
    void aiSseExecutorPropagatesMdc() throws Exception {
        assertExecutorPropagates(config.aiSseExecutor());
    }

    @Test
    void aiRagExecutorPropagatesMdc() throws Exception {
        assertExecutorPropagates(config.aiRagExecutor());
    }

    @Test
    void aiEmbeddingExecutorPropagatesMdc() throws Exception {
        assertExecutorPropagates(config.aiEmbeddingExecutor());
    }

    @Test
    void aiEmbeddingExecutorPropagatesEventId() throws Exception {
        // The RAG pipeline also relies on eventId (set by the common-mq advice chain) surviving
        // the hop into the embedding batch executor.
        ThreadPoolTaskExecutor executor = config.aiEmbeddingExecutor();
        try {
            MDC.put("traceId", "trace-evt");
            MDC.put("eventId", "evt-123");
            CompletableFuture<String> fut = CompletableFuture.supplyAsync(
                    () -> MDC.get("eventId"), executor.getThreadPoolExecutor());
            assertEquals("evt-123", fut.get());
        } finally {
            MDC.clear();
            executor.shutdown();
        }
    }

    private void assertExecutorPropagates(ThreadPoolTaskExecutor executor) throws ExecutionException, InterruptedException {
        try {
            MDC.put("traceId", "trace-abc");
            MDC.put("userId", "user-xyz");
            CompletableFuture<String[]> fut = CompletableFuture.supplyAsync(
                    () -> new String[]{MDC.get("traceId"), MDC.get("userId")},
                    executor.getThreadPoolExecutor());
            String[] captured = fut.get();
            assertEquals("trace-abc", captured[0]);
            assertEquals("user-xyz", captured[1]);
        } finally {
            MDC.clear();
            executor.shutdown();
        }
    }
}
