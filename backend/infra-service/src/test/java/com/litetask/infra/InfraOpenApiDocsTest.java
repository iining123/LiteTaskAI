package com.litetask.infra;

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

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.autoconfigure.exclude=" +
                "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                "org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        // See InfraOpenApiExportTest for why dummy storage credentials are needed.
        "litetask.storage.s3.access-key=test",
        "litetask.storage.s3.secret-key=test"
})
class InfraOpenApiDocsTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean
    private FileAssetMapper fileAssetMapper;

    @MockBean
    private FileBindingMapper fileBindingMapper;

    @MockBean
    private ProjectDocumentMapper projectDocumentMapper;

    @MockBean
    private NotificationMapper notificationMapper;

    @MockBean
    private ExportJobMapper exportJobMapper;

    @MockBean
    private ConsumedEventMapper consumedEventMapper;

    @MockBean
    private EmailLogMapper emailLogMapper;

    @MockBean
    private ObjectCleanupMapper objectCleanupMapper;

    @MockBean
    private RetentionClock retentionClock;

    @MockBean
    private RabbitTemplate rabbitTemplate;

    @MockBean
    private ObjectStorageService objectStorageService;

    @Test
    void openApiDocsReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");
    }
}
