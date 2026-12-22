package com.litetask.infra.domain.file;

/** Lifecycle of a project document's RAG indexing. */
public enum ProjectDocumentStatus {
    /** Created, waiting for ai-service to consume rag.document.index. */
    PENDING,
    /** ai-service indexed the document into rag_records. */
    INDEXED,
    /** Indexing failed in ai-service. */
    FAILED
}
