package com.litetask.ai.config;

import com.litetask.common.core.thread.MdcThreadPoolTaskExecutorFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Dedicated executors for ai-service work.
 * <p>
 * All three executors are produced by {@link MdcThreadPoolTaskExecutorFactory}, which installs
 * {@link com.litetask.common.core.thread.MdcTaskDecorator} so traceId / userId MDC is propagated
 * across CompletableFuture, SSE streams and RAG indexing tasks.
 */
@Configuration
public class AiExecutorConfig {

    public static final String AI_CALL_EXECUTOR = "aiCallExecutor";
    public static final String AI_SSE_EXECUTOR = "aiSseExecutor";
    public static final String AI_RAG_EXECUTOR = "aiRagExecutor";
    public static final String AI_EMBEDDING_EXECUTOR = "aiEmbeddingExecutor";

    /** Used for synchronous-but-long ChatClient calls wrapped in CompletableFuture. */
    @Bean(name = AI_CALL_EXECUTOR)
    public ThreadPoolTaskExecutor aiCallExecutor() {
        return MdcThreadPoolTaskExecutorFactory.create(4, 16, 200, "ai-call-");
    }

    /** Reserved for SSE streaming responses (M11). traceId must survive the stream. */
    @Bean(name = AI_SSE_EXECUTOR)
    public ThreadPoolTaskExecutor aiSseExecutor() {
        return MdcThreadPoolTaskExecutorFactory.create(2, 8, 50, "ai-sse-");
    }

    /** Reserved for RAG indexing pipeline (M12). traceId / eventId must survive the async hop. */
    @Bean(name = AI_RAG_EXECUTOR)
    public ThreadPoolTaskExecutor aiRagExecutor() {
        return MdcThreadPoolTaskExecutorFactory.create(2, 4, 100, "ai-rag-");
    }

    /**
     * Reserved for embedding-batch fan-out within RAG indexing (M12). Separate from
     * {@link #aiRagExecutor()} so a large document's parallel {@code VectorStore.add} batches
     * do not starve the per-source indexing dispatcher. Also MDC-decorated.
     */
    @Bean(name = AI_EMBEDDING_EXECUTOR)
    public ThreadPoolTaskExecutor aiEmbeddingExecutor() {
        return MdcThreadPoolTaskExecutorFactory.create(2, 4, 100, "ai-embedding-");
    }
}
