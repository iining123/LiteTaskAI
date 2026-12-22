package com.litetask.gateway.filter;

import com.litetask.common.security.JwtTokenProvider;
import io.jsonwebtoken.Claims;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Global JWT authentication filter. Validates the {@code Authorization: Bearer} token via
 * {@link JwtTokenProvider}, strips any caller-supplied user-context headers (X-User-Id /
 * X-Username / X-Auth-Source) to prevent spoofing, then re-injects them from the validated token
 * so downstream services can trust the identity. Whitelisted Ant-style path patterns bypass
 * validation. Rejects with a 401 + ApiResponse-shaped JSON body when a token is missing or invalid
 * on a non-whitelisted path. Never leaks the raw token or the JWT parse exception message.
 */
@Component
@ConfigurationProperties(prefix = "litetask.security")
@Getter
@Setter
public class GatewayJwtAuthFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(GatewayJwtAuthFilter.class);
    private final JwtTokenProvider jwtTokenProvider;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    /** Ant-style path patterns that bypass JWT validation, bound from {@code litetask.security.whitelist}. */
    private List<String> whitelist = new ArrayList<>();
    private static final String USER_ID_HEADER = "X-User-Id";
    private static final String USERNAME_HEADER = "X-Username";
    private static final String AUTH_SOURCE_HEADER = "X-Auth-Source";
    private static final int MISSING_TOKEN_CODE = 401001;
    private static final int INVALID_TOKEN_CODE = 401002;

    public GatewayJwtAuthFilter(JwtTokenProvider jwtTokenProvider) {
        this.jwtTokenProvider = jwtTokenProvider;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = sanitizeUserContextHeaders(exchange.getRequest());
        exchange = exchange.mutate().request(request).build();
        String path = request.getPath().value();

        boolean isWhitelisted = isWhitelist(path);

        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            String token = authHeader.substring(7);
            try {
                if (jwtTokenProvider.validateToken(token)) {
                    Claims claims = jwtTokenProvider.parseToken(token);
                    String userId = claims.getSubject();
                    String email = claims.get("email", String.class);

                    // Downstream services only trust user context set by gateway.
                    ServerHttpRequest mutatedRequest = request.mutate()
                            .header(USER_ID_HEADER, userId)
                            .header(USERNAME_HEADER, email)
                            .header(AUTH_SOURCE_HEADER, "gateway")
                            .build();

                    return chain.filter(exchange.mutate().request(mutatedRequest).build());
                } else if (!isWhitelisted) {
                    return unauthorized(exchange, INVALID_TOKEN_CODE, "Invalid Token");
                }
            } catch (Exception e) {
                if (!isWhitelisted) {
                    // NEVER expose the raw JWT parse exception message to the client or to
                    // logs — it can contain the token fragment. Log only the exception class
                    // and return a fixed, safe message.
                    log.warn("JWT parse failed: {}", e.getClass().getSimpleName());
                    return unauthorized(exchange, INVALID_TOKEN_CODE, "Invalid Token");
                }
            }
        } else if (!isWhitelisted) {
            return unauthorized(exchange, MISSING_TOKEN_CODE, "Missing Authorization Header");
        }

        return chain.filter(exchange);
    }

    private ServerHttpRequest sanitizeUserContextHeaders(ServerHttpRequest request) {
        return request.mutate()
                .headers(headers -> {
                    headers.remove(USER_ID_HEADER);
                    headers.remove(USERNAME_HEADER);
                    headers.remove(AUTH_SOURCE_HEADER);
                })
                .build();
    }

    private boolean isWhitelist(String path) {
        if (whitelist == null || whitelist.isEmpty()) {
            return false;
        }
        for (String pattern : whitelist) {
            if (pathMatcher.match(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange, int code, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String traceId = (String) exchange.getAttributes().get("X-Trace-Id");
        if (traceId == null) {
            traceId = "lt-" + UUID.randomUUID().toString().replace("-", "");
        }

        String body = String.format("{\"code\":%d,\"message\":\"%s\",\"data\":null,\"traceId\":\"%s\"}", code, message, traceId);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
