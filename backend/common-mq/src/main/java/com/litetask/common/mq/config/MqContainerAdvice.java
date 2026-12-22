package com.litetask.common.mq.config;

import org.aopalliance.aop.Advice;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.retry.backoff.ExponentialBackOffPolicy;
import org.springframework.retry.interceptor.RetryInterceptorBuilder;
import org.springframework.retry.policy.SimpleRetryPolicy;
import org.springframework.retry.support.RetryTemplate;

/**
 * Helpers for per-service {@code ContainerCustomizer}s that need to attach a retry advice without
 * stomping on the {@link MqMdcAdvice} that {@link RabbitConfig#rabbitListenerContainerFactory} already
 * installed on every listener container.
 *
 * <p>The fix it bakes in: {@code container.setAdviceChain(retry)} alone <em>replaced</em> the MDC
 * advice — listeners then ran with a null {@code userId}/{@code traceId} MDC, which crashed callers
 * like {@code AiCoreClient.getIssueRagContext} that round-trip the actor through MDC. Use
 * {@link #applyMdcAndRetry} from every per-service customizer instead of calling
 * {@link AbstractMessageListenerContainer#setAdviceChain} directly.
 *
 * <p>Order in the resulting chain is {@code [mdc, retry]} so MDC wraps the retry: each retry attempt
 * still sees the MDC, and the recovery callback's DLQ log line carries the correct traceId/userId.
 */
public final class MqContainerAdvice {

    private MqContainerAdvice() {}

    /**
     * Installs {@code [mdcAdvice, retryAdvice]} on the given container. Callers that need additional
     * advices should use {@link #setChain} directly.
     */
    public static void applyMdcAndRetry(AbstractMessageListenerContainer container,
                                        MqMdcAdvice mdcAdvice,
                                        Advice retryAdvice) {
        setChain(container, mdcAdvice, retryAdvice);
    }

    /** Replaces the container's advice chain with the given advices in order. */
    public static void setChain(AbstractMessageListenerContainer container, Advice... advices) {
        if (advices == null || advices.length == 0) {
            throw new IllegalArgumentException("advice chain must contain at least one advice");
        }
        container.setAdviceChain(advices);
    }

    /**
     * Builds a stateless retry interceptor with exponential backoff. Convenience for the
     * {@code attempts/initial/multiplier/max} parameters all three services duplicate.
     */
    public static Advice exponentialRetry(int maxAttempts, long initialMs, double multiplier, long maxMs) {
        ExponentialBackOffPolicy backOff = new ExponentialBackOffPolicy();
        backOff.setInitialInterval(initialMs);
        backOff.setMultiplier(multiplier);
        backOff.setMaxInterval(maxMs);

        RetryTemplate retryTemplate = new RetryTemplate();
        retryTemplate.setRetryPolicy(new SimpleRetryPolicy(maxAttempts));
        retryTemplate.setBackOffPolicy(backOff);

        return RetryInterceptorBuilder.stateless()
                .retryOperations(retryTemplate)
                .build();
    }
}
