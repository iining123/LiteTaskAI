package com.litetask.common.mq;

/**
 * Shared inter-service MQ topology constants — the message-routing contract between services.
 *
 * <p>Centralizing these here lets both the producer and the consumer of a given event declare the
 * same exchange / queue / binding names without drift. RabbitMQ merges identical declarations, so
 * it is safe (and, for cold-start ordering, desirable) for a producer to also declare the target
 * queue + binding it publishes to — e.g. identity-service declares {@link #EMAIL_QUEUE} so that an
 * {@code email.password.reset} published before infra-service has ever started is not silently
 * dropped by the topic exchange.
 */
public final class MqConstants {

    private MqConstants() {}

    // --- email ---
    /** Topic exchange for email events; {@link #EMAIL_BINDING_PATTERN} binds it to {@link #EMAIL_QUEUE}. */
    public static final String EMAIL_EXCHANGE = "email.exchange";
    /** Queue to which email events (e.g. {@link #PASSWORD_RESET_ROUTING_KEY}) are routed for consumption. */
    public static final String EMAIL_QUEUE = "infra.email.queue";
    /** Binding pattern from {@link #EMAIL_EXCHANGE} to {@link #EMAIL_QUEUE}. */
    public static final String EMAIL_BINDING_PATTERN = "email.#";
    /** Routing key for password-reset emails; published to {@link #EMAIL_EXCHANGE}. */
    public static final String PASSWORD_RESET_ROUTING_KEY = "email.password.reset";

    // --- notification ---
    /** Topic exchange for notification events; {@link #NOTIFICATION_BINDING_PATTERN} binds it to {@link #NOTIFICATION_QUEUE}. */
    public static final String NOTIFICATION_EXCHANGE = "notification.exchange";
    /** Queue to which notification events are routed for consumption. */
    public static final String NOTIFICATION_QUEUE = "infra.notification.queue";
    /** Binding pattern from {@link #NOTIFICATION_EXCHANGE} to {@link #NOTIFICATION_QUEUE}. */
    public static final String NOTIFICATION_BINDING_PATTERN = "notification.#";

    // --- export (M9 async export tasks) ---
    // infra-service publishes export.issues.requested; core-service owns the issue data, generates
    // the file and publishes export.issues.completed / export.issues.failed, which infra consumes to
    // update export_jobs. The producer of each event also declares the target queue + binding so a
    // message published before the consumer has started is retained, not dropped by the topic exchange.
    /** Topic exchange carrying async export-task events; bound to the export queues below. */
    public static final String EXPORT_EXCHANGE = "export.exchange";

    /** Routing key requesting an issue export; published by infra-service, consumed by core-service. */
    public static final String EXPORT_ISSUES_REQUESTED = "export.issues.requested";
    /** Routing key signalling that an issue-export job has started. */
    public static final String EXPORT_ISSUES_STARTED = "export.issues.started";
    /** Routing key for a successfully generated issue export; published by core-service, consumed by infra-service to update export_jobs. */
    public static final String EXPORT_ISSUES_COMPLETED = "export.issues.completed";
    /** Routing key for a failed issue export; published by core-service, consumed by infra-service to update export_jobs. */
    public static final String EXPORT_ISSUES_FAILED = "export.issues.failed";

    /** core-service consumes the request (it owns the issue rows). */
    public static final String CORE_EXPORT_QUEUE = "core.export.issues.queue";
    /** Dead-letter queue for {@link #CORE_EXPORT_QUEUE}. */
    public static final String CORE_EXPORT_DLQ = "core.export.issues.dlq";

    /** infra-service consumes completion/failure to update export_jobs. */
    public static final String INFRA_EXPORT_QUEUE = "infra.export.queue";
    /** Dead-letter queue for {@link #INFRA_EXPORT_QUEUE}. */
    public static final String INFRA_EXPORT_DLQ = "infra.export.dlq";

    // --- issue attachment count sync (infra -> core) ---
    // infra-service publishes file.issue_attachment.created / .deleted when an issue attachment is
    // uploaded or soft-deleted; core-service owns the issue rows, so it consumes these to maintain
    // the denormalized core.issues.attachment_count counter. The producer (infra) also declares the
    // target queue + binding so a message published before core has started is retained, not dropped
    // by the topic exchange — mirroring the email-event cold-start pattern above.
    /** Topic exchange for file/attachment events; {@link #FILE_ISSUE_ATTACHMENT_BINDING_PATTERN} binds it to {@link #CORE_ISSUE_ATTACHMENT_QUEUE}. */
    public static final String FILE_EXCHANGE = "file.exchange";
    /** Routing key for an uploaded issue attachment; published by infra-service, consumed by core-service to bump {@code attachment_count}. */
    public static final String FILE_ISSUE_ATTACHMENT_CREATED = "file.issue_attachment.created";
    /** Routing key for a soft-deleted issue attachment; published by infra-service, consumed by core-service to drop {@code attachment_count}. */
    public static final String FILE_ISSUE_ATTACHMENT_DELETED = "file.issue_attachment.deleted";
    /** Binding pattern from {@link #FILE_EXCHANGE} to {@link #CORE_ISSUE_ATTACHMENT_QUEUE}. */
    public static final String FILE_ISSUE_ATTACHMENT_BINDING_PATTERN = "file.issue_attachment.#";

    /** core-service consumes attachment events to update core.issues.attachment_count. */
    public static final String CORE_ISSUE_ATTACHMENT_QUEUE = "core.issue.attachment.queue";
    /** Dead-letter queue for {@link #CORE_ISSUE_ATTACHMENT_QUEUE}. */
    public static final String CORE_ISSUE_ATTACHMENT_DLQ = "core.issue.attachment.dlq";

    // --- resource purge -> object cleanup (core -> infra, plan §9.4) ---
    // core-service publishes issue.purged / project.purged / workspace.purged to work.event.exchange
    // when a 30-day retention window elapses; infra consumes them to soft-delete the affected file
    // bindings/assets/documents and enqueue durable object_cleanup_tasks (the S3 delete itself runs
    // in ObjectCleanupJob). The queue is bound with three exact routing keys (one per resource type).
    // WORK_EVENT_EXCHANGE is also declared by core-service (IssueRabbitConfig) under the same name;
    // the broker dedupes identical declarations.
    /** Topic exchange for purge/cleanup events; bound with three exact routing keys to {@link #INFRA_OBJECT_PURGE_QUEUE}. */
    public static final String WORK_EVENT_EXCHANGE = "work.event.exchange";
    /** Queue where purge events are consumed by infra-service to trigger object cleanup. */
    public static final String INFRA_OBJECT_PURGE_QUEUE = "infra.object.cleanup.purge.queue";
    /** Dead-letter queue for {@link #INFRA_OBJECT_PURGE_QUEUE}. */
    public static final String INFRA_OBJECT_PURGE_DLQ = "infra.object.cleanup.purge.dlq";
    /** consumer_name persisted into infra.consumed_events. */
    public static final String INFRA_OBJECT_PURGE_CONSUMER = "infra-object-cleanup-purge";
    /** Routing key for purged issue events; published by core-service when a retention window elapses. */
    public static final String ISSUE_PURGED_ROUTING_KEY = "issue.purged";
    /** Routing key for purged project events; published by core-service when a retention window elapses. */
    public static final String PROJECT_PURGED_ROUTING_KEY = "project.purged";
    /** Routing key for purged workspace events; published by core-service when a retention window elapses. */
    public static final String WORKSPACE_PURGED_ROUTING_KEY = "workspace.purged";
}
