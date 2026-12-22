package com.litetask.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration",
        "management.health.redis.enabled=false"
})
@AutoConfigureWebTestClient
class GatewayApplicationTests {

    @Autowired
    private WebTestClient webTestClient;

    @MockBean
    private RedisConnectionFactory redisConnectionFactory;

    @Test
    void contextLoads() {
    }

    @Test
    void openApiDocsReturnsOk() {
        // Gateway's own springdoc is pinned to /v3/api-docs/gateway (springdoc.api-docs.path)
        // so the unprefixed /v3/api-docs path is intentionally unused at the gateway. The
        // unprefixed path on every backend service still serves that service's docs and is
        // forwarded via the /v3/api-docs/{service} aggregation routes.
        webTestClient.get()
                .uri("/v3/api-docs/gateway")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .value(body -> org.assertj.core.api.Assertions.assertThat(body).contains("\"openapi\""));
    }

    @Test
    void gatewayOpenApiGroupEndpointResolves() {
        // M9.6 / P0-fix: the gateway's own docs are pinned at /v3/api-docs/gateway via
        // springdoc.api-docs.path. The aggregation routes for /identity, /core, /infra, /ai
        // are declared with order=-20 so they win against any later catch-all and forward to
        // the backend's unprefixed /v3/api-docs.
        webTestClient.get()
                .uri("/v3/api-docs/gateway")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .value(body -> org.assertj.core.api.Assertions.assertThat(body).contains("\"openapi\""));
    }

    @Test
    void swaggerUiAggregationEntryIsAccessible() {
        webTestClient.get()
                .uri("/swagger-ui.html")
                .exchange()
                .expectStatus().is3xxRedirection();
    }
}
