package com.litetask.gateway.filter;

import org.slf4j.MDC;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Global trace-id filter. Reuses the inbound X-Trace-Id header or generates an {@code lt-} UUID,
 * propagates it on the request and response, and stores it in the SLF4J MDC plus the Reactor
 * context so every downstream service log shares the correlation id. MDC entries are removed in
 * {@code doFinally} to avoid leaking between requests.
 */
@Component
public class GatewayTraceFilter implements GlobalFilter, Ordered {

    private static final String TRACE_ID_HEADER = "X-Trace-Id";
    private static final String MDC_TRACE_ID = "traceId";
    private static final String MDC_USER_ID = "userId";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String traceId = exchange.getRequest().getHeaders().getFirst(TRACE_ID_HEADER);
        if (traceId == null || traceId.isEmpty()) {
            traceId = "lt-" + UUID.randomUUID().toString().replace("-", "");
        }

        ServerHttpRequest request = exchange.getRequest().mutate()
                .header(TRACE_ID_HEADER, traceId)
                .build();

        exchange.getAttributes().put(TRACE_ID_HEADER, traceId);
        exchange.getResponse().getHeaders().add(TRACE_ID_HEADER, traceId);

        String finalTraceId = traceId;
        String userId = exchange.getRequest().getHeaders().getFirst("X-User-Id");
        String finalUserId = userId != null ? userId : "";

        Map<String, String> mdcMap = new HashMap<>();
        mdcMap.put(MDC_TRACE_ID, finalTraceId);
        if (!finalUserId.isEmpty()) {
            mdcMap.put(MDC_USER_ID, finalUserId);
        }

        MDC.setContextMap(mdcMap);

        return chain.filter(exchange.mutate().request(request).build())
                .contextWrite(context -> {
                    reactor.util.context.Context ctx = context.put("mdc", mdcMap);
                    ctx = ctx.put(MDC_TRACE_ID, finalTraceId);
                    if (!finalUserId.isEmpty()) {
                        ctx = ctx.put(MDC_USER_ID, finalUserId);
                    }
                    return ctx;
                })
                .doFinally(signalType -> {
                    MDC.remove(MDC_TRACE_ID);
                    MDC.remove(MDC_USER_ID);
                });
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
