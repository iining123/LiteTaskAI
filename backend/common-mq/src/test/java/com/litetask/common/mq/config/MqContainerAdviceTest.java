package com.litetask.common.mq.config;

import com.litetask.common.mq.support.MqMdcHelper;
import org.aopalliance.aop.Advice;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Pins the advice-chain wiring that {@link MqContainerAdvice#applyMdcAndRetry} must preserve. The
 * regression it locks in: a per-service {@code ContainerCustomizer} that called
 * {@code container.setAdviceChain(retry)} replaced common-mq's MDC interceptor outright, so the RAG
 * listener saw a null {@code userId} MDC and the AiCoreClient callback NPEd. The tests assert
 * order ({@code [mdc, retry]}), invocation semantics (MDC populated for retry's inner call, cleared
 * on return), and that the helper rejects an empty chain so a future caller can't silently regress.
 */
class MqContainerAdviceTest {

    @AfterEach
    void cleanup() {
        MDC.clear();
    }

    @Test
    void applyMdcAndRetry_installsChainInOrder() throws Exception {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer();
        MqMdcAdvice mdcAdvice = new MqMdcAdvice();
        Advice retry = (MethodInterceptor) MethodInvocation::proceed;

        MqContainerAdvice.applyMdcAndRetry(container, mdcAdvice, retry);

        Advice[] chain = readAdviceChain(container);
        assertNotNull(chain);
        assertEquals(2, chain.length);
        assertSame(mdcAdvice, chain[0], "MDC advice must wrap retry so each retry sees the MDC");
        assertSame(retry, chain[1]);
    }

    @Test
    void mdcAdvice_populatesMdcFromHeadersAndRestoresAfterInvocation() throws Throwable {
        UUID eventId = UUID.randomUUID();
        MessageProperties props = new MessageProperties();
        props.setHeader(MqMdcHelper.HEADER_TRACE_ID, "lt-trace-1");
        props.setHeader(MqMdcHelper.HEADER_USER_ID, "user-1");
        props.setHeader(MqMdcHelper.HEADER_EVENT_ID, eventId.toString());
        Message message = new Message(new byte[0], props);

        AtomicReference<String> seenUser = new AtomicReference<>();
        AtomicReference<String> seenTrace = new AtomicReference<>();
        MqMdcAdvice mdcAdvice = new MqMdcAdvice();

        mdcAdvice.invoke(invocation(new Object[]{message}, () -> {
            seenTrace.set(MDC.get("traceId"));
            seenUser.set(MDC.get("userId"));
            return null;
        }));

        assertEquals("lt-trace-1", seenTrace.get());
        assertEquals("user-1", seenUser.get());
        // The advice must not leak MDC out of the listener invocation — restored by finally.
        assertNull(MDC.get("traceId"));
        assertNull(MDC.get("userId"));
    }

    @Test
    void setChain_rejectsEmptyChainSoCallersCannotSilentlyDropMdc() {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer();
        assertThrows(IllegalArgumentException.class, () -> MqContainerAdvice.setChain(container));
    }

    @Test
    void exponentialRetry_returnsRetryAdvice() {
        Advice retry = MqContainerAdvice.exponentialRetry(3, 1000L, 2.0, 10000L);
        assertNotNull(retry);
    }

    private static Advice[] readAdviceChain(SimpleMessageListenerContainer container) throws Exception {
        // getAdviceChain is protected on AbstractMessageListenerContainer.
        Method m = container.getClass().getSuperclass().getDeclaredMethod("getAdviceChain");
        m.setAccessible(true);
        return (Advice[]) m.invoke(container);
    }

    private static MethodInvocation invocation(Object[] args, ThrowingSupplier body) {
        return new MethodInvocation() {
            @Override
            public Method getMethod() {
                return null;
            }

            @Override
            public Object[] getArguments() {
                return args;
            }

            @Override
            public Object proceed() throws Throwable {
                return body.get();
            }

            @Override
            public Object getThis() {
                return null;
            }

            @Override
            public java.lang.reflect.AccessibleObject getStaticPart() {
                return null;
            }
        };
    }

    @FunctionalInterface
    private interface ThrowingSupplier {
        Object get() throws Throwable;
    }
}
