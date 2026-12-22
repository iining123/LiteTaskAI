package com.litetask.gateway.openapi;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M15-5: exports the gateway-service OpenAPI document to docs/api/openapi/gateway-openapi.json.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration",
        "management.health.redis.enabled=false"
})
@AutoConfigureWebTestClient
class GatewayOpenApiExportTest {

    @Autowired
    private WebTestClient webTestClient;

    @MockBean
    private RedisConnectionFactory redisConnectionFactory;

    @Test
    void exportOpenApiToDocsFolder() throws Exception {
        EntityExchangeResult<String> result = webTestClient.get()
                .uri("/v3/api-docs/gateway")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult();

        String body = result.getResponseBody();
        assertThat(body).isNotNull().contains("\"openapi\"");

        Path out = resolveDocsPath("gateway-openapi.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, body);
    }

    private static Path resolveDocsPath(String filename) {
        Path cwd = Paths.get("").toAbsolutePath();
        Path repoRoot = "gateway-service".equals(cwd.getFileName().toString())
                ? cwd.getParent() : cwd;
        return repoRoot.resolve("docs/api/openapi").resolve(filename);
    }
}
