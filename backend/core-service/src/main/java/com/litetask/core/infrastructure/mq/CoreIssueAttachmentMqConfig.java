package com.litetask.core.infrastructure.mq;

import com.litetask.common.mq.MqConstants;
import com.litetask.common.mq.config.MqContainerAdvice;
import com.litetask.common.mq.config.MqMdcAdvice;
import org.aopalliance.aop.Advice;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * core-service consumer topology + dedicated listener factory for attachment-count sync events.
 *
 * <p>infra-service publishes {@code file.issue_attachment.created/deleted} to {@code file.exchange}
 * when an issue attachment is uploaded or soft-deleted; core owns {@code core.issues}, so it
 * consumes these to maintain the denormalized {@code attachment_count} counter (see
 * {@link CoreIssueAttachmentCountWorker}). infra also declares this queue + binding so an event
 * published before core has started is retained — the broker dedupes these identical declarations.
 *
 * <p>A dedicated {@link SimpleRabbitListenerContainerFactory} is declared (rather than relying on a
 * {@code ContainerCustomizer} bean) so the retry + DLQ-rejection behaviour is self-contained: it
 * composes {@code [mdcAdvice, retryAdvice]} (MDC wraps each retry attempt) and rejects on exhaustion
 * (requeue=false) so a poison payload or a persistently failing UPDATE lands in the DLQ instead of
 * looping. The counter update is a single fast statement, so a tight 3-attempt backoff is plenty.
 */
@Configuration
public class CoreIssueAttachmentMqConfig {

    /** consumer_name persisted into {@code core.consumed_events} for idempotent consumption. */
    public static final String ISSUE_ATTACHMENT_CONSUMER = "core-issue-attachment-count";

    /** Bean name of the dedicated listener factory; referenced from the worker's @RabbitListener. */
    public static final String ATTACHMENT_FACTORY = "attachmentListenerContainerFactory";

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_INITIAL_MS = 1000L;
    private static final double RETRY_MULTIPLIER = 2.0;
    private static final long RETRY_MAX_MS = 10000L;

    /**
     * Durable queue holding attachment-count sync events
     * ({@link MqConstants#CORE_ISSUE_ATTACHMENT_QUEUE}). Declared with an
     * {@code x-dead-letter-exchange} of {@code ""} and {@code x-dead-letter-routing-key}
     * {@link MqConstants#CORE_ISSUE_ATTACHMENT_DLQ}, so a rejected (requeue=false) message is
     * routed to the DLQ.
     */
    @Bean
    public Queue coreIssueAttachmentQueue() {
        // Rejected (requeue=false) messages flow to the default exchange ("") which delivers by
        // routing-key == queue name, landing in the DLQ.
        return QueueBuilder.durable(MqConstants.CORE_ISSUE_ATTACHMENT_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", MqConstants.CORE_ISSUE_ATTACHMENT_DLQ)
                .build();
    }

    /**
     * Durable dead-letter queue ({@link MqConstants#CORE_ISSUE_ATTACHMENT_DLQ}) for attachment-count
     * sync events that failed past the retry limit or carried a poison payload.
     */
    @Bean
    public Queue coreIssueAttachmentDlq() {
        return QueueBuilder.durable(MqConstants.CORE_ISSUE_ATTACHMENT_DLQ).build();
    }

    /**
     * Binds {@link #coreIssueAttachmentQueue()} to the {@code file.exchange} topic exchange with
     * {@link MqConstants#FILE_ISSUE_ATTACHMENT_BINDING_PATTERN}, delivering both
     * {@code file.issue_attachment.created} and {@code file.issue_attachment.deleted} events.
     *
     * @param fileExchange the file/attachment topic exchange
     * @return the queue→exchange binding
     */
    @Bean
    public Binding coreIssueAttachmentBinding(TopicExchange fileExchange) {
        return BindingBuilder.bind(coreIssueAttachmentQueue())
                .to(fileExchange)
                .with(MqConstants.FILE_ISSUE_ATTACHMENT_BINDING_PATTERN);
    }

    /**
     * Dedicated {@link SimpleRabbitListenerContainerFactory} (bean name
     * {@link #ATTACHMENT_FACTORY}) used by {@link CoreIssueAttachmentCountWorker}'s listener.
     *
     * <p>Every container it creates gets the {@code [mdc, retry]} advice chain and
     * {@code defaultRequeueRejected} set to {@code false}, so a poison payload or a persistently
     * failing UPDATE is rejected (requeue=false) and routed to the DLQ instead of looping.
     *
     * @param connectionFactory the RabbitMQ {@link ConnectionFactory} the factory creates containers from
     * @param messageConverter  the {@link Jackson2JsonMessageConverter} used to deserialize incoming messages
     * @param mqMdcAdvice       the common-mq MDC advice applied around each retry attempt
     * @return the configured listener container factory
     */
    @Bean(ATTACHMENT_FACTORY)
    // Lazy, NOT @ConditionalOnBean(ConnectionFactory): this is a component-scanned @Configuration, so
    // it is processed before the deferred RabbitAutoConfiguration registers the ConnectionFactory —
    // @ConditionalOnBean would therefore evaluate before that bean exists, always be false, skip the
    // factory, and the worker's @RabbitListener(containerFactory=...) hard reference would abort
    // startup ("bean 'attachmentListenerContainerFactory' could not be found"). @Lazy defers creation
    // until the listener endpoint is registered, which only happens under @EnableRabbit — i.e. exactly
    // when RabbitAutoConfiguration is active and the ConnectionFactory exists. In test contexts that
    // exclude RabbitAutoConfiguration there is no @EnableRabbit, the endpoint is never registered, and
    // this factory is never instantiated, so no ConnectionFactory is required.
    @Lazy
    public SimpleRabbitListenerContainerFactory attachmentListenerContainerFactory(
            ConnectionFactory connectionFactory,
            Jackson2JsonMessageConverter messageConverter,
            MqMdcAdvice mqMdcAdvice) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter);
        // [mdc, retry] — equivalent to MqContainerAdvice.applyMdcAndRetry, set on the factory so it is
        // copied onto every container this factory creates. MDC wraps retry so each attempt (and the
        // DLQ log line on exhaustion) carries the correct traceId/userId.
        Advice retry = MqContainerAdvice.exponentialRetry(
                MAX_ATTEMPTS, RETRY_INITIAL_MS, RETRY_MULTIPLIER, RETRY_MAX_MS);
        factory.setAdviceChain(mqMdcAdvice, retry);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }
}
