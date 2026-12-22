package com.litetask.gateway;

import com.litetask.common.redis.limiter.RateLimiter;
import com.litetask.gateway.filter.RateLimitFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {
    private RateLimiter limiter;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        limiter = mock(RateLimiter.class);
        Map<String, Integer> counts = new HashMap<>();
        when(limiter.tryAcquire(anyString(), anyInt(), anyLong())).thenAnswer(call ->
                counts.merge(call.getArgument(0), 1, Integer::sum) <= (int) call.getArgument(1));
        filter = new RateLimitFilter(limiter);
    }

    private MockServerWebExchange request(HttpMethod method, String path, String user) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(method, path).header("X-User-Id", user));
        filter.filter(exchange, next -> {
            next.getResponse().setStatusCode(HttpStatus.OK);
            return Mono.empty();
        }).block();
        return exchange;
    }

    @Test
    void historyAndUsageReadsDoNotSpendGenerationBudget() {
        for (int i = 0; i < 20; i++) {
            assertThat(request(HttpMethod.GET, "/api/v1/ai/conversations", "alice")
                    .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(request(HttpMethod.GET, "/api/v1/ai/usage/requests", "alice")
                    .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        for (int i = 0; i < 10; i++) {
            assertThat(request(HttpMethod.POST, "/api/v1/ai/requests", "alice")
                    .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        MockServerWebExchange denied = request(HttpMethod.POST, "/api/v1/ai/requests", "alice");
        assertThat(denied.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(denied.getResponse().getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(denied.getResponse().getBodyAsString().block()).contains("429001");
        assertThat(request(HttpMethod.GET, "/api/v1/ai/usage/summary", "alice")
                .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(request(HttpMethod.POST, "/api/v1/ai/requests", "bob")
                .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void exhaustedGenerationBudgetDoesNotBlockConfirmationCancellationOrDeletion() {
        for (int i = 0; i < 11; i++) request(HttpMethod.POST, "/api/v1/ai/requests", "alice");
        for (String path : new String[]{"/api/v1/ai/actions/a/confirm", "/api/v1/ai/actions/b/reject",
                "/api/v1/ai/requests/c/cancel"}) {
            assertThat(request(HttpMethod.POST, path, "alice").getResponse().getStatusCode())
                    .isEqualTo(HttpStatus.OK);
        }
        assertThat(request(HttpMethod.DELETE, "/api/v1/ai/conversations/d", "alice")
                .getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(limiter, times(4)).tryAcquire("ratelimit:ai-control:user:alice", 60, 60L);
    }

    @Test
    void legacyGenerationRemainsLimitedAndReadBudgetIsFinite() {
        for (int i = 0; i < 10; i++) request(HttpMethod.POST, "/api/v1/ai/assist", "alice");
        assertThat(request(HttpMethod.POST, "/api/v1/ai/issues/task/summarize", "alice")
                .getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        for (int i = 0; i < 600; i++) request(HttpMethod.GET, "/api/v1/ai/usage/summary", "alice");
        assertThat(request(HttpMethod.GET, "/api/v1/ai/conversations", "alice")
                .getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }
}
