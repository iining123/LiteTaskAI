package com.litetask.ai.rag;

/**
 * Source types indexed into the RAG vector store. Persisted into each {@code rag_records}
 * row's metadata as {@code sourceType} so similarity searches can be filtered / sources can
 * be described back to the caller.
 */
public enum RagSourceType {
    /** A single Issue, indexed whole as one structured-text document (never chunked). */
    ISSUE,
    /** A single Comment, indexed whole and stamped with its parent {@code issueId}. */
    COMMENT,
    /** A Project Document, chunked into ~500-800 token windows by {@link RagTextSplitter}. */
    DOCUMENT
}
