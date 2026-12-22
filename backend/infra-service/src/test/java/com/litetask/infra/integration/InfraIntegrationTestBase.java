package com.litetask.infra.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Base class for infra-service integration tests: provisions real PostgreSQL (Flyway-applied
 * {@code infra} schema) and real RabbitMQ broker (so {@code @RabbitListener} containers, the
 * retry/DLQ topology, and idempotency constraints are exercised against the real things, not mocks).
 *
 * <p>Disabled automatically when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
public abstract class InfraIntegrationTestBase {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("litetask_backend")
            .withUsername("litetask")
            .withPassword("litetask_test")
            .withUrlParam("currentSchema", "infra");

    @Container
    static RabbitMQContainer rabbitmq = new RabbitMQContainer("rabbitmq:4-management");

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        // Postgres + Flyway against the infra schema.
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.schemas", () -> "infra");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");

        // RabbitMQ — use the container's default "/" vhost regardless of application.yml.
        registry.add("spring.rabbitmq.host", rabbitmq::getHost);
        registry.add("spring.rabbitmq.port", rabbitmq::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbitmq::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbitmq::getAdminPassword);
        registry.add("spring.rabbitmq.virtual-host", () -> "/");

        // Object storage — supply dummy non-blank credentials. CommonFileAutoConfiguration's
        // s3Client/s3Presigner beans are unconditional, and AwsBasicCredentials.create rejects
        // null/blank values, so the test ApplicationContext fails to load without these.
        // Tests that need the real ObjectStorageService either mock it or replace the bean.
        registry.add("litetask.storage.s3.access-key", () -> "test");
        registry.add("litetask.storage.s3.secret-key", () -> "test");
    }
}
