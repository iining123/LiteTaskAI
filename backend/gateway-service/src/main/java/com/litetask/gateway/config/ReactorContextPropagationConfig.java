package com.litetask.gateway.config;

import io.micrometer.context.ThreadLocalAccessor;
import jakarta.annotation.PostConstruct;
import org.slf4j.MDC;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Hooks;
import io.micrometer.context.ContextRegistry;

/**
 * Enables automatic Reactor context propagation and registers a {@link ThreadLocalAccessor} so the
 * SLF4J MDC entries (traceId / userId) set by gateway filters are restored on whichever thread
 * continues the reactive chain.
 */
@Configuration
public class ReactorContextPropagationConfig {

    @PostConstruct
    public void init() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(new MdcThreadLocalAccessor());
        Hooks.enableAutomaticContextPropagation();
    }

    /**
     * Copies the SLF4J MDC map to and from the Reactor context so MDC entries survive thread hops
     * across reactive operators.
     */
    static class MdcThreadLocalAccessor implements ThreadLocalAccessor<java.util.Map<String, String>> {

        @Override
        public Object key() {
            return "mdc";
        }

        @Override
        public java.util.Map<String, String> getValue() {
            return MDC.getCopyOfContextMap();
        }

        @Override
        public void setValue(java.util.Map<String, String> value) {
            if (value != null) {
                MDC.setContextMap(value);
            } else {
                MDC.clear();
            }
        }

        @Override
        public void setValue() {
            MDC.clear();
        }
    }
}
