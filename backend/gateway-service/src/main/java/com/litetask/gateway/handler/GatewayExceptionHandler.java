package com.litetask.gateway.handler;

import com.litetask.common.core.util.SensitiveDataMasker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Last-resort reactive error handler. Renders unhandled upstream exceptions as ApiResponse-shaped
 * JSON with an HTTP status derived from {@link ResponseStatusException}, or 500/504 defaults.
 * Error messages and stack traces are sanitized via {@link SensitiveDataMasker} so Authorization
 * headers, JWT tokens or API keys leaked by an upstream error response never reach the logs.
 */
@Component
@Order(-1)
public class GatewayExceptionHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayExceptionHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        ServerHttpResponse response = exchange.getResponse();
        if (response.isCommitted()) {
            return Mono.error(ex);
        }

        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        int status = 500;
        int code = 500;
        String message = "Internal Server Error";

        if (ex instanceof ResponseStatusException rse) {
            status = rse.getStatusCode().value();
            code = status;
            message = rse.getReason() != null ? rse.getReason() : rse.getStatusCode().toString();
        } else if (ex instanceof java.util.concurrent.TimeoutException) {
            status = 504;
            code = 504;
            message = "Gateway Timeout";
        } else {
            // NEVER log the raw exception — ex.getMessage() may carry Authorization headers,
            // JWT tokens, or API keys leaked by an upstream error response. Log only a
            // sanitized message, and use a sanitized clone for the stack trace.
            log.error("Gateway unhandled exception class={} message={}",
                    ex.getClass().getName(), SensitiveDataMasker.maskBody(ex.getMessage()));
        }

        response.setStatusCode(HttpStatusCode.valueOf(status));

        String traceId = (String) exchange.getAttributes().get("X-Trace-Id");
        if (traceId == null) {
            traceId = exchange.getRequest().getHeaders().getFirst("X-Trace-Id");
        }
        if (traceId == null) {
            traceId = "lt-" + UUID.randomUUID().toString().replace("-", "");
        }

        String body = String.format("{\"code\":%d,\"message\":\"%s\",\"data\":null,\"traceId\":\"%s\"}", code, message, traceId);
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }
}
