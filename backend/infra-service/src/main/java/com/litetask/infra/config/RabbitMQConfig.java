package com.litetask.infra.config;

import com.litetask.common.mq.MqConstants;
import com.litetask.common.mq.config.MqContainerAdvice;
import com.litetask.common.mq.config.MqMdcAdvice;
import org.aopalliance.aop.Advice;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * infra-service RabbitMQ topology + consumer retry/DLQ.
 *
 * <p>infra only <em>consumes</em> notification and email events (it does not publish them), so this
 * config declares the exchanges it binds to (the broker dedupes identical declarations made by
 * core-service / identity-service), the main queues, their dead-letter queues, and a container
 * customizer that retries a failing message a few times before rejecting it (requeue=false) so the
 * queue's {@code x-dead-letter-exchange} routes it to the DLQ. Exchange / queue / binding names are
 * shared via {@link MqConstants} so producers and consumers cannot drift.
 */
@Configuration
public class RabbitMQConfig {

    /** Topic exchange for RAG document index-result callbacks (ai-service publishes, infra consumes). */
    public static final String RAG_EXCHANGE = "rag.exchange";

    /** Exchanges infra binds its notification/email consumer queues to (also declared upstream; the broker dedupes). */
    public static final String NOTIFICATION_EXCHANGE = MqConstants.NOTIFICATION_EXCHANGE;
    public static final String EMAIL_EXCHANGE = MqConstants.EMAIL_EXCHANGE;

    /** Main consumer queues and their dead-letter queues for notification and email events. */
    public static final String NOTIFICATION_QUEUE = MqConstants.NOTIFICATION_QUEUE;
    public static final String EMAIL_QUEUE = MqConstants.EMAIL_QUEUE;
    public static final String NOTIFICATION_DLQ = "infra.notification.dlq";
    public static final String EMAIL_DLQ = "infra.email.dlq";

    /** consumer_name values persisted into {@code consumed_events}. */
    public static final String NOTIFICATION_CONSUMER = "infra-notification";
    public static final String EMAIL_CONSUMER = "infra-email";

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_INITIAL_MS = 1000L;
    private static final double RETRY_MULTIPLIER = 2.0;
    private static final long RETRY_MAX_MS = 10000L;

    @Bean
    public TopicExchange ragExchange() {
        return ExchangeBuilder.topicExchange(RAG_EXCHANGE).durable(true).build();
    }

    @Bean
    public TopicExchange notificationExchange() {
        return ExchangeBuilder.topicExchange(NOTIFICATION_EXCHANGE).durable(true).build();
    }

    @Bean
    public TopicExchange emailExchange() {
        return ExchangeBuilder.topicExchange(EMAIL_EXCHANGE).durable(true).build();
    }

    // --- export ---
    /** Exchange and queue/DLQ names for issue-export result events ({@code export.issues.*}), shared with core-service. */
    public static final String EXPORT_EXCHANGE = MqConstants.EXPORT_EXCHANGE;
    public static final String INFRA_EXPORT_QUEUE = MqConstants.INFRA_EXPORT_QUEUE;
    public static final String INFRA_EXPORT_DLQ = MqConstants.INFRA_EXPORT_DLQ;

    @Bean
    public TopicExchange exportExchange() {
        // Same exchange core-service declares (the broker dedupes identical declarations).
        return ExchangeBuilder.topicExchange(EXPORT_EXCHANGE).durable(true).build();
    }

    @Bean
    public Queue infraExportQueue() {
        return QueueBuilder.durable(INFRA_EXPORT_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", INFRA_EXPORT_DLQ)
                .build();
    }

    @Bean
    public Queue infraExportDlq() {
        return QueueBuilder.durable(INFRA_EXPORT_DLQ).build();
    }

    @Bean
    public Binding infraExportStartedBinding() {
        return BindingBuilder.bind(infraExportQueue()).to(exportExchange())
                .with(MqConstants.EXPORT_ISSUES_STARTED);
    }

    @Bean
    public Binding infraExportCompletedBinding() {
        return BindingBuilder.bind(infraExportQueue()).to(exportExchange())
                .with(MqConstants.EXPORT_ISSUES_COMPLETED);
    }

    @Bean
    public Binding infraExportFailedBinding() {
        return BindingBuilder.bind(infraExportQueue()).to(exportExchange())
                .with(MqConstants.EXPORT_ISSUES_FAILED);
    }

    // --- issue attachment count sync (infra publishes, core consumes) ---
    // infra publishes file.issue_attachment.* here; core owns core.issues.attachment_count. As the
    // producer, infra also declares core's queue + binding so an event published before core has
    // ever started is retained rather than dropped by the topic exchange (the broker dedupes the
    // identical declarations core-service makes).
    @Bean
    public TopicExchange fileExchange() {
        return ExchangeBuilder.topicExchange(MqConstants.FILE_EXCHANGE).durable(true).build();
    }

    @Bean
    public Queue coreIssueAttachmentQueue() {
        return QueueBuilder.durable(MqConstants.CORE_ISSUE_ATTACHMENT_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", MqConstants.CORE_ISSUE_ATTACHMENT_DLQ)
                .build();
    }

    @Bean
    public Queue coreIssueAttachmentDlq() {
        return QueueBuilder.durable(MqConstants.CORE_ISSUE_ATTACHMENT_DLQ).build();
    }

    @Bean
    public Binding coreIssueAttachmentBinding() {
        return BindingBuilder.bind(coreIssueAttachmentQueue()).to(fileExchange())
                .with(MqConstants.FILE_ISSUE_ATTACHMENT_BINDING_PATTERN);
    }

    @Bean
    public Queue notificationQueue() {
        // Rejected (requeue=false) messages flow to the default exchange ("") which delivers by
        // routing-key == queue name, landing in the DLQ.
        return QueueBuilder.durable(NOTIFICATION_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", NOTIFICATION_DLQ)
                .build();
    }

    @Bean
    public Queue emailQueue() {
        return QueueBuilder.durable(EMAIL_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", EMAIL_DLQ)
                .build();
    }

    @Bean
    public Queue notificationDlq() {
        return QueueBuilder.durable(NOTIFICATION_DLQ).build();
    }

    @Bean
    public Queue emailDlq() {
        return QueueBuilder.durable(EMAIL_DLQ).build();
    }

    @Bean
    public Binding notificationBinding() {
        return BindingBuilder.bind(notificationQueue())
                .to(notificationExchange())
                .with("notification.#");
    }

    @Bean
    public Binding emailBinding() {
        return BindingBuilder.bind(emailQueue())
                .to(emailExchange())
                .with("email.#");
    }

    // --- rag document index-result callback (ai-service -> infra-service) ---
    /** Queue, DLQ, routing keys, and consumer name for RAG document index-result callbacks. */
    public static final String RAG_DOCUMENT_QUEUE = "infra.rag-document.queue";
    public static final String RAG_DOCUMENT_DLQ = "infra.rag-document.dlq";
    public static final String RAG_DOCUMENT_INDEXED = "rag.document.indexed";
    public static final String RAG_DOCUMENT_FAILED = "rag.document.failed";
    public static final String RAG_DOCUMENT_CONSUMER = "infra-rag-document";

    @Bean
    public Queue ragDocumentQueue() {
        return QueueBuilder.durable(RAG_DOCUMENT_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RAG_DOCUMENT_DLQ)
                .build();
    }

    @Bean
    public Queue ragDocumentDlq() {
        return QueueBuilder.durable(RAG_DOCUMENT_DLQ).build();
    }

    @Bean
    public Binding ragDocumentIndexedBinding() {
        return BindingBuilder.bind(ragDocumentQueue()).to(ragExchange()).with(RAG_DOCUMENT_INDEXED);
    }

    @Bean
    public Binding ragDocumentFailedBinding() {
        return BindingBuilder.bind(ragDocumentQueue()).to(ragExchange()).with(RAG_DOCUMENT_FAILED);
    }

    // --- resource purge -> object cleanup (core publishes *.purged, infra consumes; plan §9.4) ---
    // core-service publishes issue/project/workspace.purged to work.event.exchange when a 30-day
    // retention window elapses; infra binds one queue with three exact routing keys and consumes
    // them in ResourcePurgedConsumer to soft-delete + enqueue S3-cleanup tasks. The exchange is also
    // declared by core-service (IssueRabbitConfig) under the same name; the broker dedupes.
    @Bean
    public TopicExchange workEventExchange() {
        return ExchangeBuilder.topicExchange(MqConstants.WORK_EVENT_EXCHANGE).durable(true).build();
    }

    @Bean
    public Queue infraObjectPurgeQueue() {
        return QueueBuilder.durable(MqConstants.INFRA_OBJECT_PURGE_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", MqConstants.INFRA_OBJECT_PURGE_DLQ)
                .build();
    }

    @Bean
    public Queue infraObjectPurgeDlq() {
        return QueueBuilder.durable(MqConstants.INFRA_OBJECT_PURGE_DLQ).build();
    }

    @Bean
    public Binding infraObjectPurgeIssueBinding() {
        return BindingBuilder.bind(infraObjectPurgeQueue()).to(workEventExchange())
                .with(MqConstants.ISSUE_PURGED_ROUTING_KEY);
    }

    @Bean
    public Binding infraObjectPurgeProjectBinding() {
        return BindingBuilder.bind(infraObjectPurgeQueue()).to(workEventExchange())
                .with(MqConstants.PROJECT_PURGED_ROUTING_KEY);
    }

    @Bean
    public Binding infraObjectPurgeWorkspaceBinding() {
        return BindingBuilder.bind(infraObjectPurgeQueue()).to(workEventExchange())
                .with(MqConstants.WORKSPACE_PURGED_ROUTING_KEY);
    }

    /**
     * Applies a stateless retry interceptor to every listener container: {@link #MAX_ATTEMPTS}
     * attempts with exponential backoff, after which the default
     * {@code RejectAndDontRequeueRecoverer} rejects the message (requeue=false) so it is routed to
     * the DLQ via the queue's {@code x-dead-letter-exchange} argument.
     *
     * <p>Composes with the {@link MqMdcAdvice} that common-mq already installed on every container;
     * see {@link MqContainerAdvice#applyMdcAndRetry}.
     */
    @Bean
    public ContainerCustomizer<SimpleMessageListenerContainer> retryContainerCustomizer(MqMdcAdvice mqMdcAdvice) {
        Advice retry = MqContainerAdvice.exponentialRetry(
                MAX_ATTEMPTS, RETRY_INITIAL_MS, RETRY_MULTIPLIER, RETRY_MAX_MS);
        return container -> {
            MqContainerAdvice.applyMdcAndRetry(container, mqMdcAdvice, retry);
            container.setDefaultRequeueRejected(false);
        };
    }
}
