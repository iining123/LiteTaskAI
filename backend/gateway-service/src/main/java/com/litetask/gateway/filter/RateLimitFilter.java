package com.litetask.gateway.filter;

import com.litetask.common.redis.limiter.RateLimiter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Global rate-limit filter backed by the shared Redis {@link RateLimiter}. Applies per-path quotas
 * keyed by IP and/or authenticated user id: 10/min for login (per IP), 10/min for AI generation
 * (per user, falling back to IP), 600/min for authenticated requests and 60/min for anonymous
 * requests. Returns HTTP 429 with an ApiResponse-shaped JSON body when a quota is hit.
 */
@Component
public class RateLimitFilter implements GlobalFilter, Ordered {

    private static final int TOO_MANY_REQUESTS_CODE = 429001;

    private final RateLimiter rateLimiter;

    public RateLimitFilter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();

        String ip = getClientIp(request);
        String userId = request.getHeaders().getFirst("X-User-Id");

        String limitKey;
        int maxRequests;
        long periodSeconds = 60; // 1 minute window

        if (path.startsWith("/api/v1/auth/login")) {
            // Login interface limit: 10 req/min per IP
            limitKey = "ratelimit:login:ip:" + ip;
            maxRequests = 10;
        } else if (path.startsWith("/api/v1/ai/") && !isReadRequest(request)) {
            // Reading history/usage must not consume the model-generation budget.
            boolean control = isControlRequest(request);
            String bucket = control ? "ai-control" : "ai";
            if (userId != null && !userId.isEmpty()) {
                limitKey = "ratelimit:" + bucket + ":user:" + userId;
            } else {
                limitKey = "ratelimit:" + bucket + ":ip:" + ip;
            }
            maxRequests = control ? 60 : 10;
        } else {
            // General requests limit
            if (userId != null && !userId.isEmpty()) {
                // Authenticated user: 600 req/min
                limitKey = "ratelimit:default:user:" + userId;
                maxRequests = 600;
            } else {
                // Anonymous: 60 req/min
                limitKey = "ratelimit:default:ip:" + ip;
                maxRequests = 60;
            }
        }

        boolean allowed = rateLimiter.tryAcquire(limitKey, maxRequests, periodSeconds);
        if (!allowed) {
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            // Conservative backoff: every counter window lasts at most 60 seconds.
            response.getHeaders().set("Retry-After", Long.toString(periodSeconds));

            String traceId = (String) exchange.getAttributes().get("X-Trace-Id");
            if (traceId == null) {
                traceId = "lt-" + UUID.randomUUID().toString().replace("-", "");
            }

            String body = String.format("{\"code\":%d,\"message\":\"Too Many Requests\",\"data\":null,\"traceId\":\"%s\"}", TOO_MANY_REQUESTS_CODE, traceId);
            DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
            return response.writeWith(Mono.just(buffer));
        }

        return chain.filter(exchange);
    }

    private boolean isReadRequest(ServerHttpRequest request) {
        return request.getMethod() == HttpMethod.GET || request.getMethod() == HttpMethod.HEAD
                || request.getMethod() == HttpMethod.OPTIONS;
    }

    private boolean isControlRequest(ServerHttpRequest request) {
        String path = request.getPath().value();
        return request.getMethod() == HttpMethod.DELETE
                || path.startsWith("/api/v1/ai/actions/")
                || (request.getMethod() == HttpMethod.POST
                    && path.matches("/api/v1/ai/requests/[^/]+/cancel"));
    }

    private String getClientIp(ServerHttpRequest request) {
        String ip = request.getHeaders().getFirst("X-Forwarded-For");
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getHeaders().getFirst("Proxy-Client-IP");
        }
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getHeaders().getFirst("WL-Proxy-Client-IP");
        }
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            InetSocketAddress remoteAddress = request.getRemoteAddress();
            if (remoteAddress != null) {
                ip = remoteAddress.getAddress().getHostAddress();
            }
        }
        if (ip != null && ip.contains(",")) {
            ip = ip.split(",")[0].trim();
        }
        return ip != null ? ip : "127.0.0.1";
    }

    @Override
    public int getOrder() {
        // Must run after GatewayJwtAuthFilter (which adds X-User-Id header)
        return Ordered.HIGHEST_PRECEDENCE + 30;
    }
}
