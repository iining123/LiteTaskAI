package com.litetask.infra.openapi;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.file.ObjectStorageService;
import com.litetask.infra.infrastructure.mapper.ConsumedEventMapper;
import com.litetask.infra.infrastructure.mapper.EmailLogMapper;
import com.litetask.infra.infrastructure.mapper.ExportJobMapper;
import com.litetask.infra.infrastructure.mapper.FileAssetMapper;
import com.litetask.infra.infrastructure.mapper.FileBindingMapper;
import com.litetask.infra.infrastructure.mapper.NotificationMapper;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M15-5: exports the infra-service OpenAPI document to docs/api/openapi/infra-openapi.json.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=" +
                "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        // ObjectStorageService is @MockBean'd above, but the s3Client / s3Presigner @Beans in
        // CommonFileAutoConfiguration are unconditional. AwsBasicCredentials.create(null, null)
        // throws "Access key ID cannot be blank" at bean construction. Supply dummy non-blank
        // values so the bean wires up — never used because the service is mocked.
        "litetask.storage.s3.access-key=test",
        "litetask.storage.s3.secret-key=test"
})
class InfraOpenApiExportTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean private FileAssetMapper fileAssetMapper;
    @MockBean private FileBindingMapper fileBindingMapper;
    @MockBean private ProjectDocumentMapper projectDocumentMapper;
    @MockBean private NotificationMapper notificationMapper;
    @MockBean private ExportJobMapper exportJobMapper;
    @MockBean private ConsumedEventMapper consumedEventMapper;
    @MockBean private EmailLogMapper emailLogMapper;
    @MockBean private ObjectCleanupMapper objectCleanupMapper;
    @MockBean private RetentionClock retentionClock;
    @MockBean private RabbitTemplate rabbitTemplate;
    @MockBean private ObjectStorageService objectStorageService;

    @Test
    void exportOpenApiToDocsFolder() throws Exception {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");

        Path out = resolveDocsPath("infra-openapi.json");
        Files.createDirectories(out.getParent());
        // springdoc records the test web server URL in servers[0].url. Under RANDOM_PORT that's a
        // random port like http://localhost:40135, which churns the exported doc on every run and
        // looks broken to anyone reading it. Normalize to this service's canonical dev port so the
        // doc stays stable and useful.
        String normalized = response.getBody().replaceAll(
                "\"url\"\\s*:\\s*\"http://localhost:\\d+\"",
                "\"url\":\"http://localhost:8083\"");
        Files.writeString(out, normalized);
    }

    /**
     * Contract test: the recoverable-delete trash / restore endpoints must be present in the
     * exported OpenAPI document (task card D #9). Asserts the path templates and the new
     * TrashItemResponse schema are referenced.
     */
    @Test
    void trashAndRestoreEndpointsArePresentInOpenApi() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body).contains("/api/v1/files/{fileId}/restore");
        assertThat(body).contains("/api/v1/files/trash");
        assertThat(body).contains("/api/v1/projects/{projectId}/documents/{documentId}/restore");
        assertThat(body).contains("/api/v1/projects/{projectId}/documents/trash");
        assertThat(body).contains("TrashItemResponse");
    }

    private static Path resolveDocsPath(String filename) {
        Path cwd = Paths.get("").toAbsolutePath();
        Path repoRoot = "infra-service".equals(cwd.getFileName().toString())
                ? cwd.getParent() : cwd;
        return repoRoot.resolve("docs/api/openapi").resolve(filename);
    }
}
