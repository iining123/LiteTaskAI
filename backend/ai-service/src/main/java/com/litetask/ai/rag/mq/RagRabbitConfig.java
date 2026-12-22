package com.litetask.ai.rag.mq;

import com.litetask.common.mq.config.MqContainerAdvice;
import com.litetask.common.mq.config.MqMdcAdvice;
import org.aopalliance.aop.Advice;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ai-service RAG consumer topology + retry/DLQ. Mirrors infra-service's {@code RabbitMQConfig}:
 * declares {@code rag.exchange} (dedupes with the producer's declaration), the {@code ai.rag.queue}
 * bound to the three {@code rag.*} routing keys, its DLQ, and a container customizer that retries
 * a failing message a few times before rejecting it (requeue=false) so the queue's
 * {@code x-dead-letter-exchange} routes it to the DLQ.
 *
 * <p>The {@code rabbitListenerContainerFactory} from common-mq installs the traceId/userId/eventId
 * MDC advice chain, so every consumer invocation starts with the original publisher's MDC. This
 * config's {@code ContainerCustomizer} must compose with that advice (via
 * {@link com.litetask.common.mq.config.MqContainerAdvice#applyMdcAndRetry}) instead of replacing it
 * — otherwise the retry interceptor silently drops the MDC and downstream callers see a null actor.
 */
@Configuration
public class RagRabbitConfig {

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_INITIAL_MS = 1000L;
    private static final double RETRY_MULTIPLIER = 2.0;
    private static final long RETRY_MAX_MS = 10000L;

    @Bean
    public TopicExchange ragExchange() {
        return new TopicExchange(RagMqConstants.RAG_EXCHANGE, true, false);
    }

    /**
     * The {@code work.event.exchange} Core publishes lifecycle events to (OutboxEventPublisher routes
     * non-{@code rag.*} events here). Declared by ai-service too so a lifecycle event published
     * before ai-service has started is retained by the topic exchange, not dropped (same cold-start
     * pattern as {@code rag.exchange}). Broker dedupes identical declarations with Core's.
     */
    @Bean
    public TopicExchange workEventExchange() {
        return new TopicExchange(RagMqConstants.WORK_EVENT_EXCHANGE, true, false);
    }

    @Bean
    public Queue ragQueue() {
        return QueueBuilder.durable(RagMqConstants.RAG_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RagMqConstants.RAG_DLQ)
                .build();
    }

    @Bean
    public Queue ragDlq() {
        return QueueBuilder.durable(RagMqConstants.RAG_DLQ).build();
    }

    /**
     * Lifecycle queue bound to {@code work.event.exchange} for the 9 lifecycle routing keys. Consumed
     * by the same {@link com.litetask.ai.rag.mq.RagIndexConsumer} (which listens on both queues) so
     * scope delete/reindex + conversation cleanup share the idempotency ledger and retry/DLQ chain.
     */
    @Bean
    public Queue ragLifecycleQueue() {
        return QueueBuilder.durable(RagMqConstants.LIFECYCLE_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", RagMqConstants.LIFECYCLE_DLQ)
                .build();
    }

    @Bean
    public Queue ragLifecycleDlq() {
        return QueueBuilder.durable(RagMqConstants.LIFECYCLE_DLQ).build();
    }

    @Bean
    public Binding ragIssueIndexBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_ISSUE_INDEX);
    }

    @Bean
    public Binding ragCommentIndexBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_COMMENT_INDEX);
    }

    @Bean
    public Binding ragDocumentIndexBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_DOCUMENT_INDEX);
    }

    @Bean
    public Binding ragIssueDeleteBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_ISSUE_DELETE);
    }

    @Bean
    public Binding ragCommentDeleteBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_COMMENT_DELETE);
    }

    @Bean
    public Binding ragDocumentDeleteBinding() {
        return BindingBuilder.bind(ragQueue()).to(ragExchange()).with(RagMqConstants.RAG_DOCUMENT_DELETE);
    }

    /**
     * Binds the lifecycle queue to {@code work.event.exchange} for the 9 lifecycle routing keys
     * (issue/project/workspace x deleted/restored/purged). One {@link org.springframework.amqp.core.Declarables}
     * bean registers all 9 so the topology stays in one place.
     */
    @Bean
    public org.springframework.amqp.core.Declarables lifecycleBindings() {
        org.springframework.amqp.core.Queue q = ragLifecycleQueue();
        org.springframework.amqp.core.TopicExchange ex = workEventExchange();
        return new org.springframework.amqp.core.Declarables(
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.ISSUE_DELETED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.ISSUE_RESTORED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.ISSUE_PURGED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.PROJECT_DELETED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.PROJECT_RESTORED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.PROJECT_PURGED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.WORKSPACE_DELETED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.WORKSPACE_RESTORED),
                BindingBuilder.bind(q).to(ex).with(RagMqConstants.WORKSPACE_PURGED));
    }

    /**
     * Applies a stateless retry interceptor to the RAG listener container: {@link #MAX_ATTEMPTS}
     * attempts with exponential backoff, after which the message is rejected (requeue=false) and
     * routed to the DLQ via the queue's {@code x-dead-letter-exchange} argument.
     *
     * <p>Composes with the {@link MqMdcAdvice} that common-mq already installed on every container —
     * prior versions called {@code container.setAdviceChain(retry)} which silently replaced the MDC
     * interceptor, leaving listeners with a null {@code userId} MDC and NPEing the
     * {@code AiCoreClient} actor round-trip. {@link MqContainerAdvice#applyMdcAndRetry} reinstalls
     * {@code [mdc, retry]} explicitly so the MDC wraps each retry attempt and the DLQ log line still
     * carries traceId/userId.
     */
    @Bean
    public ContainerCustomizer<SimpleMessageListenerContainer> ragRetryContainerCustomizer(MqMdcAdvice mqMdcAdvice) {
        Advice retry = MqContainerAdvice.exponentialRetry(
                MAX_ATTEMPTS, RETRY_INITIAL_MS, RETRY_MULTIPLIER, RETRY_MAX_MS);
        return container -> {
            MqContainerAdvice.applyMdcAndRetry(container, mqMdcAdvice, retry);
            container.setDefaultRequeueRejected(false);
        };
    }
}
