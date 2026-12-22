package com.litetask.gateway;

import com.litetask.common.security.JwtTokenProvider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.cloud.gateway.server.webflux.routes[0].id=identity-service",
        "spring.cloud.gateway.server.webflux.routes[0].uri=http://localhost:${mock.backend.port}",
        "spring.cloud.gateway.server.webflux.routes[0].predicates[0]=Path=/api/v1/auth/**",
        "spring.cloud.gateway.server.webflux.routes[1].id=core-service",
        "spring.cloud.gateway.server.webflux.routes[1].uri=http://localhost:${mock.backend.port}",
        "spring.cloud.gateway.server.webflux.routes[1].predicates[0]=Path=/api/v1/users/**,/api/v1/workspaces/**,/api/v1/projects/**,/api/v1/issues/**,/api/v1/comments/**,/api/v1/issue-labels/**,/api/v1/issue-states/**",
        "spring.cloud.gateway.server.webflux.routes[2].id=infra-service",
        "spring.cloud.gateway.server.webflux.routes[2].uri=http://localhost:${mock.backend.port}",
        "spring.cloud.gateway.server.webflux.routes[2].predicates[0]=Path=/api/v1/files/**,/api/v1/notifications/**,/api/v1/exports/**",
        "spring.cloud.gateway.server.webflux.routes[3].id=ai-service",
        "spring.cloud.gateway.server.webflux.routes[3].uri=http://localhost:${mock.backend.port}",
        "spring.cloud.gateway.server.webflux.routes[3].predicates[0]=Path=/api/v1/ai/**"
})
@AutoConfigureWebTestClient
@Testcontainers
public class GatewayIntegrationTest {

    private static final String REDIS_PASSWORD = "litetask_gateway_test";

    @Container
    private static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:8-alpine"))
                    .withCommand("redis-server", "--requirepass", REDIS_PASSWORD)
                    .withExposedPorts(6379);

    private static HttpServer mockBackend;
    private static int mockBackendPort;
    private static final List<HttpExchange> recordedRequests = new CopyOnWriteArrayList<>();

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private WebTestClient serverWebTestClient;

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @BeforeAll
    public static void startMockBackend() throws Exception {
        mockBackend = HttpServer.create(new InetSocketAddress(0), 0);
        mockBackendPort = mockBackend.getAddress().getPort();
        mockBackend.createContext("/", exchange -> {
            recordedRequests.add(exchange);
            String responseBody = "{\"code\":0,\"message\":\"success\",\"data\":\"mock-backend\"}";
            byte[] responseBytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, responseBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        });
        mockBackend.start();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("mock.backend.port", () -> mockBackendPort);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> REDIS_PASSWORD);
    }

    @AfterAll
    public static void stopMockBackend() {
        if (mockBackend != null) {
            mockBackend.stop(0);
        }
    }

    @BeforeEach
    public void setup() {
        recordedRequests.clear();
        serverWebTestClient = WebTestClient.bindToServer()
                .baseUrl("http://localhost:" + port)
                .build();
        // Clear rate limiter keys in Redis before each test
        Set<String> keys = redisTemplate.keys("ratelimit:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    @Test
    public void testWhitelistPath_noToken_success() {
        webTestClient.post()
                .uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"test@litetask.com\",\"password\":\"password\"}")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.message").isEqualTo("success");

        assertThat(recordedRequests).hasSize(1);
        HttpExchange receivedRequest = recordedRequests.get(0);
        assertThat(receivedRequest.getRequestURI().getPath()).isEqualTo("/api/v1/auth/login");
        String traceId = receivedRequest.getRequestHeaders().getFirst("X-Trace-Id");
        assertThat(traceId).isNotEmpty();
    }

    @Test
    public void testNonWhitelistPath_noToken_unauthorized() {
        webTestClient.get()
                .uri("/api/v1/projects")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo(401001)
                .jsonPath("$.message").isEqualTo("Missing Authorization Header")
                .jsonPath("$.traceId").isNotEmpty();

        assertThat(recordedRequests).isEmpty();
    }

    @Test
    public void testNonWhitelistPath_invalidToken_unauthorized() {
        webTestClient.get()
                .uri("/api/v1/projects")
                .header(HttpHeaders.AUTHORIZATION, "Bearer invalid_token_value")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo(401002)
                .jsonPath("$.message").isEqualTo("Invalid Token")
                .jsonPath("$.traceId").isNotEmpty();

        assertThat(recordedRequests).isEmpty();
    }

    @Test
    public void testNonWhitelistPath_validToken_successAndHeadersPropagated() {
        UUID userId = UUID.randomUUID();
        String email = "test@litetask.com";
        String displayName = "Test User";
        String token = jwtTokenProvider.generateToken(userId, email, displayName);

        webTestClient.get()
                .uri("/api/v1/projects")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .header("X-User-Id", "spoofed-user")
                .header("X-Username", "spoofed@example.com")
                .header("X-Auth-Source", "client")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.message").isEqualTo("success");

        assertThat(recordedRequests).hasSize(1);
        HttpExchange receivedRequest = recordedRequests.get(0);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-User-Id")).isEqualTo(userId.toString());
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Username")).isEqualTo(email);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Auth-Source")).isEqualTo("gateway");
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Trace-Id")).isNotEmpty();
    }

    @Test
    public void testIssueLabelsRoute_validToken_successAndHeadersPropagated() {
        UUID userId = UUID.randomUUID();
        String email = "test@litetask.com";
        String displayName = "Test User";
        String token = jwtTokenProvider.generateToken(userId, email, displayName);

        webTestClient.get()
                .uri("/api/v1/issue-labels")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.message").isEqualTo("success");

        assertThat(recordedRequests).hasSize(1);
        HttpExchange receivedRequest = recordedRequests.get(0);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-User-Id")).isEqualTo(userId.toString());
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Username")).isEqualTo(email);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Auth-Source")).isEqualTo("gateway");
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Trace-Id")).isNotEmpty();
    }

    @Test
    public void testIssueStatesRoute_validToken_successAndHeadersPropagated() {
        UUID userId = UUID.randomUUID();
        String email = "test@litetask.com";
        String displayName = "Test User";
        String token = jwtTokenProvider.generateToken(userId, email, displayName);

        webTestClient.get()
                .uri("/api/v1/issue-states")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.message").isEqualTo("success");

        assertThat(recordedRequests).hasSize(1);
        HttpExchange receivedRequest = recordedRequests.get(0);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-User-Id")).isEqualTo(userId.toString());
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Username")).isEqualTo(email);
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Auth-Source")).isEqualTo("gateway");
        assertThat(receivedRequest.getRequestHeaders().getFirst("X-Trace-Id")).isNotEmpty();
    }

    @Test
    public void testCorsPreflight_success() {
        serverWebTestClient.options()
                .uri("/api/v1/projects")
                .header(HttpHeaders.ORIGIN, "http://localhost:3000")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:3000")
                .expectHeader().value(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, value -> assertThat(value).contains("GET"));

        assertThat(recordedRequests).isEmpty();
    }

    @Test
    public void testRateLimiter_loginEndpoint() {
        int loginLimit = 10;
        for (int i = 0; i < loginLimit; i++) {
            webTestClient.post()
                    .uri("/api/v1/auth/login")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"email\":\"test@litetask.com\",\"password\":\"password\"}")
                    .exchange()
                    .expectStatus().isOk();
        }

        webTestClient.post()
                .uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"email\":\"test@litetask.com\",\"password\":\"password\"}")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectBody()
                .jsonPath("$.code").isEqualTo(429001)
                .jsonPath("$.message").isEqualTo("Too Many Requests");
    }
}
