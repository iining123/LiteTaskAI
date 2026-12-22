package com.litetask.identity.openapi;

import com.litetask.identity.infrastructure.mapper.LoginLogMapper;
import com.litetask.identity.infrastructure.mapper.PasswordResetTokenMapper;
import com.litetask.identity.infrastructure.mapper.RefreshTokenMapper;
import com.litetask.identity.infrastructure.mapper.UsersAuthMapper;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M15-5: exports the identity-service OpenAPI document to docs/api/openapi/identity-openapi.json
 * during a normal `mvn test` run. Pairs with the Bruno collection generation step.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdentityOpenApiExportTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean
    private UsersAuthMapper usersAuthMapper;
    @MockBean
    private RefreshTokenMapper refreshTokenMapper;
    @MockBean
    private PasswordResetTokenMapper passwordResetTokenMapper;
    @MockBean
    private LoginLogMapper loginLogMapper;
    @MockBean
    private RedisTemplate<String, Object> redisTemplate;
    @MockBean
    private RabbitTemplate rabbitTemplate;

    @Test
    void exportOpenApiToDocsFolder() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");

        Path out = resolveDocsPath("identity-openapi.json");
        Files.createDirectories(out.getParent());
        // Normalize springdoc's RANDOM_PORT server URL to the canonical dev port — see
        // InfraOpenApiExportTest for the rationale.
        String normalized = response.getBody().replaceAll(
                "\"url\"\\s*:\\s*\"http://localhost:\\d+\"",
                "\"url\":\"http://localhost:8081\"");
        Files.writeString(out, normalized);
    }

    private static Path resolveDocsPath(String filename) {
        // Tests run from <module>/, repo root is parent.
        Path cwd = Paths.get("").toAbsolutePath();
        Path repoRoot = "identity-service".equals(cwd.getFileName().toString())
                ? cwd.getParent() : cwd;
        return repoRoot.resolve("docs/api/openapi").resolve(filename);
    }
}
