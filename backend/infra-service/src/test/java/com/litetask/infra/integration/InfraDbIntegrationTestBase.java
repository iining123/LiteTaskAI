package com.litetask.infra.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Postgres-only base for infra-service mapper integration tests (no RabbitMQ broker).
 *
 * <p>Excludes {@code RabbitAutoConfiguration} and {@code @MockBean}s {@link org.springframework.amqp.rabbit.core.RabbitTemplate}
 * so the context loads without a broker and the {@code @RabbitListener} endpoints do not start.
 * (infra-service has no Redis dependency, so RedisAutoConfiguration is not on the classpath and is
 * not excluded.) {@link com.litetask.common.file.ObjectStorageService} stays real - the best-effort
 * {@code BucketInitializer} just warns when S3 is unreachable (dummy credentials) and the mapper
 * tests never touch object storage.
 *
 * <p>Uses a singleton {@link PostgreSQLContainer} (started once per JVM, kept until exit) so the
 * cached Spring context's datasource URL stays valid across multiple test classes extending this
 * base - the inherited-static-{@code @Container} stop/restart-on-new-port pattern would otherwise
 * leave the cached context pointing at a dead port.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "litetask.storage.s3.access-key=test",
        "litetask.storage.s3.secret-key=test"
})
public abstract class InfraDbIntegrationTestBase {

    private static final PostgreSQLContainer<?> postgres = startContainerIfAvailable();

    private static PostgreSQLContainer<?> startContainerIfAvailable() {
        try {
            DockerClientFactory.instance().client();
        } catch (Throwable t) {
            return null; // no Docker; @Testcontainers(disabledWithoutDocker = true) skips the tests
        }
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:15-alpine")
                .withDatabaseName("litetask_backend")
                .withUsername("litetask")
                .withPassword("litetask_test")
                .withUrlParam("currentSchema", "infra");
        container.start();
        return container;
    }

    @MockBean
    protected org.springframework.amqp.rabbit.core.RabbitTemplate rabbitTemplate;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        if (postgres == null) {
            return;
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.schemas", () -> "infra");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.cloud.nacos.discovery.enabled", () -> "false");
        registry.add("spring.cloud.discovery.enabled", () -> "false");
    }
}
