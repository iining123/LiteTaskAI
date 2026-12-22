package com.litetask.ai.rag.mq;

/**
 * ai-service RAG RabbitMQ topology constants. The {@code rag.exchange} is declared identically
 * by core-service / infra-service (the broker dedupes identical declarations); ai-service only
 * needs to declare its own queue + DLQ + bindings so a {@code rag.*} message published before
 * ai-service has started is retained by the topic exchange, not dropped.
 */
public final class RagMqConstants {

    private RagMqConstants() {}

    public static final String RAG_EXCHANGE = "rag.exchange";

    public static final String RAG_QUEUE = "ai.rag.queue";
    public static final String RAG_DLQ = "ai.rag.dlq";

    public static final String RAG_ISSUE_INDEX = "rag.issue.index";
    public static final String RAG_COMMENT_INDEX = "rag.comment.index";
    public static final String RAG_DOCUMENT_INDEX = "rag.document.index";

    public static final String RAG_ISSUE_DELETE = "rag.issue.delete";
    public static final String RAG_COMMENT_DELETE = "rag.comment.delete";
    public static final String RAG_DOCUMENT_DELETE = "rag.document.delete";

    /** Routing keys ai-service publishes to report Project Document indexing outcome back. */
    public static final String RAG_DOCUMENT_INDEXED = "rag.document.indexed";
    public static final String RAG_DOCUMENT_FAILED = "rag.document.failed";

    /** Consumer name used as the idempotency-claim key {@code (eventId, ai-rag)} on rag.consumed_events. */
    public static final String RAG_CONSUMER = "ai-rag";

    // --- lifecycle events (recoverable-delete, task card F) -----------------------
    // Core publishes {issue|project|workspace}.{deleted|restored|purged} on work.event.exchange
    // (OutboxEventPublisher routes non-rag.* events there). ai-service consumes them on a dedicated
    // queue so RagIndexConsumer can drive RAG scope delete/reindex + (on purge) conversation cleanup.
    public static final String WORK_EVENT_EXCHANGE = "work.event.exchange";

    public static final String LIFECYCLE_QUEUE = "ai.rag.lifecycle.queue";
    public static final String LIFECYCLE_DLQ = "ai.rag.lifecycle.dlq";

    public static final String ISSUE_DELETED = "issue.deleted";
    public static final String ISSUE_RESTORED = "issue.restored";
    public static final String ISSUE_PURGED = "issue.purged";
    public static final String PROJECT_DELETED = "project.deleted";
    public static final String PROJECT_RESTORED = "project.restored";
    public static final String PROJECT_PURGED = "project.purged";
    public static final String WORKSPACE_DELETED = "workspace.deleted";
    public static final String WORKSPACE_RESTORED = "workspace.restored";
    public static final String WORKSPACE_PURGED = "workspace.purged";

    /** The lifecycle event types RagIndexConsumer routes to {@link com.litetask.ai.rag.RagLifecycleHandler}. */
    public static final java.util.Set<String> LIFECYCLE_EVENTS = java.util.Set.of(
            ISSUE_DELETED, ISSUE_RESTORED, ISSUE_PURGED,
            PROJECT_DELETED, PROJECT_RESTORED, PROJECT_PURGED,
            WORKSPACE_DELETED, WORKSPACE_RESTORED, WORKSPACE_PURGED);
}
