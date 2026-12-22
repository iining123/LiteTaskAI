package com.litetask.common.mq.config;

import com.litetask.common.mq.EventEnvelope;
import com.litetask.common.mq.support.MqMdcHelper;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.amqp.core.Message;

import java.util.Map;

/**
 * Single shared {@link MethodInterceptor} that populates {@code traceId}/{@code userId}/{@code eventId}
 * MDC from the incoming AMQP message (and any {@link EventEnvelope} parameter) for the duration of a
 * listener invocation. Restores the previous MDC on the way out.
 *
 * <p>Exposed as a {@code @Bean} (see {@link RabbitConfig#mqMdcAdvice()}) so per-service
 * {@code ContainerCustomizer}s that need to attach a retry interceptor can combine it explicitly:
 * <pre>
 *   container.setAdviceChain(mdcAdvice, retryAdvice);
 * </pre>
 * This avoids the prior bug where {@code container.setAdviceChain(retry)} silently replaced the MDC
 * advice that {@code SimpleRabbitListenerContainerFactory} had already copied onto the container —
 * leaving listeners with a null {@code userId} MDC and breaking downstream callbacks (e.g. RAG's
 * {@code AiCoreClient.getIssueRagContext}).
 *
 * <p>Order matters: MDC must wrap retry so each retry attempt still sees the MDC, and so the recovery
 * callback's DLQ log line carries traceId/userId.
 */
public final class MqMdcAdvice implements MethodInterceptor {

    /**
     * Scans the invocation arguments for a {@link Message} and/or {@link EventEnvelope},
     * populates the {@code traceId}/{@code userId}/{@code eventId} MDC via
     * {@link MqMdcHelper#captureAndSet}, proceeds with the listener, and restores the
     * previous MDC in a {@code finally} block.
     */
    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        Message message = null;
        EventEnvelope<?> envelope = null;
        for (Object arg : invocation.getArguments()) {
            if (arg instanceof Message m) {
                message = m;
            } else if (arg instanceof EventEnvelope<?> e) {
                envelope = e;
            }
        }
        String[] mdc = MqMdcHelper.extract(message, envelope);
        Map<String, String> previous = MqMdcHelper.captureAndSet(mdc[0], mdc[1], mdc[2]);
        try {
            return invocation.proceed();
        } finally {
            MqMdcHelper.restore(previous);
        }
    }
}
