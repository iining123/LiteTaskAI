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
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * core-service consumer topology for {@code export.issues.requested}.
 *
 * <p>core owns the issue rows, so it is the consumer of the export request (infra only records the
 * job). This declares the durable queue + binding + DLQ so a request published before core started is
 * retained, and a container customizer that retries a failing message a few times before rejecting it
 * (requeue=false) so the queue's {@code x-dead-letter-exchange} routes it to the DLQ — mirroring
 * infra-service's notification/email handling.
 */
@Configuration
public class CoreExportMqConfig {

    public static final String EXPORT_CONSUMER = "core-export-issues";

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_INITIAL_MS = 2000L;
    private static final double RETRY_MULTIPLIER = 2.0;
    private static final long RETRY_MAX_MS = 30000L;

    /**
     * Durable queue holding {@code export.issues.requested} messages
     * ({@link MqConstants#CORE_EXPORT_QUEUE}). Declared with an {@code x-dead-letter-exchange} of
     * {@code ""} and {@code x-dead-letter-routing-key} {@link MqConstants#CORE_EXPORT_DLQ}, so a
     * rejected (requeue=false) message is routed to the DLQ.
     */
    @Bean
    public Queue coreExportQueue() {
        // Rejected (requeue=false) messages flow to the default exchange ("") which delivers by
        // routing-key == queue name, landing in the DLQ.
        return QueueBuilder.durable(MqConstants.CORE_EXPORT_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", MqConstants.CORE_EXPORT_DLQ)
                .build();
    }

    /**
     * Durable dead-letter queue ({@link MqConstants#CORE_EXPORT_DLQ}) that receives export request
     * messages whose processing failed past the retry limit or was otherwise rejected.
     */
    @Bean
    public Queue coreExportDlq() {
        return QueueBuilder.durable(MqConstants.CORE_EXPORT_DLQ).build();
    }

    /**
     * Binds {@link #coreExportQueue()} to the {@code export.exchange} topic exchange with routing
     * key {@link MqConstants#EXPORT_ISSUES_REQUESTED} — only the request event is delivered to core;
     * completion/failure events stay on infra-service's queue.
     *
     * @param exportExchange the export topic exchange
     * @return the queue→exchange binding
     */
    @Bean
    public Binding coreExportBinding(TopicExchange exportExchange) {
        // Only the request is routed to core — completion/failure stay on infra's queue.
        return BindingBuilder.bind(coreExportQueue())
                .to(exportExchange)
                .with(MqConstants.EXPORT_ISSUES_REQUESTED);
    }

    /**
     * Retries a failing export request {@link #MAX_ATTEMPTS} times with exponential backoff, then
     * rejects it (requeue=false) so it lands in the DLQ. Export generation can be long and heavy, so
     * the backoff is more conservative than infra's notification/email retry.
     *
     * <p>Composes with the {@link MqMdcAdvice} that common-mq already installed on every container;
     * see {@link MqContainerAdvice#applyMdcAndRetry}.
     */
    @Bean
    public ContainerCustomizer<SimpleMessageListenerContainer> exportRetryContainerCustomizer(MqMdcAdvice mqMdcAdvice) {
        Advice retry = MqContainerAdvice.exponentialRetry(
                MAX_ATTEMPTS, RETRY_INITIAL_MS, RETRY_MULTIPLIER, RETRY_MAX_MS);
        return container -> {
            // Export generation is CPU/IO heavy and not safe to run concurrently for the same job;
            // a single consumer thread keeps memory bounded and preserves keyset ordering.
            container.setConcurrentConsumers(1);
            container.setMaxConcurrentConsumers(1);
            MqContainerAdvice.applyMdcAndRetry(container, mqMdcAdvice, retry);
            container.setDefaultRequeueRejected(false);
        };
    }
}
