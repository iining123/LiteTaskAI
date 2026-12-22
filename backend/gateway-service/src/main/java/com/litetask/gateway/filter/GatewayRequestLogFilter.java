package com.litetask.gateway.filter;

import com.litetask.common.core.util.SensitiveDataMasker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

/**
 * Global access-log filter that logs each request/response pair (method, path, masked query,
 * trace id, user id, headers, status, duration). Sensitive header and query values are masked
 * via {@link SensitiveDataMasker} before they reach the log.
 */
@Component
public class GatewayRequestLogFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(GatewayRequestLogFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        long startTime = System.currentTimeMillis();

        String method = request.getMethod().name();
        String uri = request.getURI().getPath();
        String query = request.getURI().getQuery();

        Map<String, String> headers = extractAndMaskHeaders(request);
        String maskedQuery = maskQueryString(query);

        String traceId = exchange.getAttribute("X-Trace-Id");
        String userId = request.getHeaders().getFirst("X-User-Id");

        log.info("Gateway Request START: method={}, uri={}, query={}, traceId={}, userId={}, headers={}",
                method, uri, maskedQuery, traceId, userId, headers);

        return chain.filter(exchange).then(Mono.deferContextual(ctx -> {
            long durationMs = System.currentTimeMillis() - startTime;
            int status = exchange.getResponse().getStatusCode() != null
                    ? exchange.getResponse().getStatusCode().value() : 200;

            String ctxTraceId = ctx.getOrDefault("traceId", traceId);
            String ctxUserId = ctx.getOrDefault("userId", userId);

            log.info("Gateway Request END: method={}, uri={}, status={}, durationMs={}, traceId={}, userId={}",
                    method, uri, status, durationMs, ctxTraceId, ctxUserId);
            return Mono.empty();
        }));
    }

    private Map<String, String> extractAndMaskHeaders(ServerHttpRequest request) {
        Map<String, String> headers = new HashMap<>();
        request.getHeaders().forEach((name, values) -> {
            String value = values != null && !values.isEmpty() ? values.get(0) : "";
            headers.put(name, SensitiveDataMasker.mask(name, value));
        });
        return headers;
    }

    private String maskQueryString(String query) {
        if (query == null || query.isEmpty()) {
            return query;
        }
        String[] pairs = query.split("&");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.length; i++) {
            String pair = pairs[i];
            int idx = pair.indexOf("=");
            if (idx > 0) {
                String key = pair.substring(0, idx);
                String value = pair.substring(idx + 1);
                sb.append(key).append("=").append(SensitiveDataMasker.mask(key, value));
            } else {
                sb.append(pair);
            }
            if (i < pairs.length - 1) {
                sb.append("&");
            }
        }
        return sb.toString();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }
}
