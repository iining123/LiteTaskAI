package com.litetask.ai.rag;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * RAG retrieval + indexing tuning, bound to {@code litetask.ai.rag}.
 *
 * <p>The actual {@link org.springframework.ai.embedding.EmbeddingModel} and
 * {@link org.springframework.ai.vectorstore.VectorStore} beans are created by Spring AI
 * starters; these properties only describe the search / chunking parameters ai-service applies
 * on top of them.
 */
@Data
@ConfigurationProperties(prefix = "litetask.ai.rag")
public class RagProperties {

    /** Default topK for the RAG similarity search. */
    private int topK = 5;

    /** Cosine similarity threshold below which results are discarded. */
    private double similarityThreshold = 0.6;

    /** Target chunk size in tokens for Project Document splitting (500-800 recommended). */
    private int documentChunkSize = 800;

    /** Overlap in tokens between consecutive document chunks (80-120 recommended). */
    private int documentOverlap = 100;

    /** Number of documents embedded per VectorStore.add batch. */
    private int embeddingBatchSize = 20;

    /** Independent retention for terminal {@code rag_index_jobs}; unrelated to business soft-delete. */
    private Duration indexJobTtl = Duration.ofDays(30);

    /**
     * Independent retention for lifecycle watermarks. Kept longer than the default 30-day business
     * retention so delayed lifecycle deliveries cannot be accepted after their ordering guard vanishes.
     */
    private Duration lifecycleStateTtl = Duration.ofDays(90);

    /** Maximum rows deleted from each operational table in one cleanup batch. */
    private int operationsCleanupBatchSize = 500;

    /** Maximum cleanup batches per table and scheduled run. */
    private int operationsCleanupMaxBatchesPerRun = 20;
}
