package com.litetask.infra.integration;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MinIOContainer;

/**
 * Base for {@link ObjectCleanupJobIntegrationTest}: extends {@link InfraDbIntegrationTestBase} (real
 * PostgreSQL via Flyway-applied {@code infra} schema, mocked RabbitTemplate, no broker) and adds a
 * real S3-compatible {@link MinIOContainer} so the cleanup job's {@code deleteObject} path is
 * exercised against a real object store (task card E #8).
 *
 * <p>The MinIO container is a JVM-singleton (started once, like the parent's PostgreSQL) so the
 * cached Spring context's S3 endpoint stays valid across multiple test classes extending this base.
 * It is started defensively (try/catch -> null) so class loading does not blow up when Docker is
 * absent - {@code @Testcontainers(disabledWithoutDocker = true)} (inherited) then skips the class.
 *
 * <p>Overrides the parent's dummy {@code test/test} S3 credentials with MinIO's real credentials
 * (a {@code @DynamicPropertySource} has higher precedence than {@code @SpringBootTest} properties),
 * and enables the object-cleanup feature ({@code enabled=true}) so the conditional
 * service / transaction-service / job beans materialize. The scheduler's fixed-delay is set to 1h so
 * the {@code @Scheduled} entry does NOT fire during the test; tests call the service directly.
 */
public abstract class InfraObjectCleanupIntegrationTestBase extends InfraDbIntegrationTestBase {

    private static final MinIOContainer MINIO = startMinioIfAvailable();

    @SuppressWarnings("rawtypes")
    private static MinIOContainer startMinioIfAvailable() {
        try {
            DockerClientFactory.instance().client();
        } catch (Throwable t) {
            return null; // no Docker; @Testcontainers(disabledWithoutDocker = true) skips the class
        }
        try {
            MinIOContainer container = new MinIOContainer("minio/minio:RELEASE.2024-09-13T20-26-02Z")
                    .withUserName("minioadmin")
                    .withPassword("minioadmin");
            container.start();
            return container;
        } catch (Throwable t) {
            return null; // image pull / start failure; tests skip themselves via assumeTrue
        }
    }

    @DynamicPropertySource
    static void configureObjectCleanup(DynamicPropertyRegistry registry) {
        if (MINIO == null) {
            // MinIO unavailable: keep the feature disabled so the context still loads; tests skip
            // themselves via assumeTrue(cleanupService != null).
            registry.add("litetask.retention.object-cleanup.enabled", () -> "false");
            return;
        }
        // Point the real S3ObjectStorageService at MinIO (overrides the parent's dummy test/test creds).
        registry.add("litetask.storage.s3.endpoint", MINIO::getS3URL);
        registry.add("litetask.storage.s3.access-key", MINIO::getUserName);
        registry.add("litetask.storage.s3.secret-key", MINIO::getPassword);
        registry.add("litetask.storage.s3.region", () -> "us-east-1");
        registry.add("litetask.storage.s3.path-style-access", () -> "true");
        // Materialize the conditional cleanup beans.
        registry.add("litetask.retention.object-cleanup.enabled", () -> "true");
        // 1h delay so the @Scheduled entry never fires during the test; tests call the service directly.
        registry.add("litetask.retention.object-cleanup.delay-ms", () -> "3600000");
        // Same for the expiry scanner's @Scheduled: tests invoke it directly.
        registry.add("litetask.retention.object-cleanup.expiry-scan-ms", () -> "3600000");
        registry.add("litetask.retention.object-cleanup.batch-size", () -> "5");
        registry.add("litetask.retention.object-cleanup.max-retries", () -> "3");
        registry.add("litetask.retention.object-cleanup.lease-duration", () -> "PT2S");
        registry.add("litetask.retention.object-cleanup.backoff-base-ms", () -> "1000");
        registry.add("litetask.retention.object-cleanup.backoff-max-ms", () -> "5000");
    }
}
