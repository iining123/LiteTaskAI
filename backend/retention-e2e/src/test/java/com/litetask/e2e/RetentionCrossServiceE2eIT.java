package com.litetask.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.security.JwtTokenProvider;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eu.rekawek.toxiproxy.model.Toxic;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MinIOContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.ToxiproxyContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task card G's real cross-service acceptance suite.
 *
 * <p>Gateway, Core, Infra and AI run as four isolated executable-jar processes. PostgreSQL/pgvector,
 * RabbitMQ, Redis and MinIO are real containers. Every business request enters through Gateway with
 * a Bearer token; only internal-state assertions and expiry backdating use direct infrastructure
 * access. RabbitMQ and S3 failures are injected through Toxiproxy, and all eventual assertions use
 * Awaitility (never fixed sleeps).
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RetentionCrossServiceE2eIT {

    private static final String DB_USER = "litetask";
    private static final String DB_PASS = "litetask_e2e";
    private static final String RABBIT_USER = "litetask_e2e";
    private static final String RABBIT_PASS = "litetask_e2e_rabbit";
    private static final String REDIS_PASS = "litetask_e2e_redis";
    private static final String MINIO_USER = "minioadmin";
    private static final String MINIO_PASS = "minioadmin";
    private static final String JWT_SECRET = "litetask_e2e_jwt_secret_that_is_at_least_32_bytes_long";
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg16")
            .withDatabaseName("litetask_backend")
            .withUsername(DB_USER)
            .withPassword(DB_PASS)
            .withNetwork(NETWORK)
            .withNetworkAliases("postgres")
            .withInitScript("db/retention-e2e-init.sql");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management")
            .withAdminUser(RABBIT_USER)
            .withAdminPassword(RABBIT_PASS)
            .withNetwork(NETWORK)
            .withNetworkAliases("rabbitmq");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8-alpine"))
            .withCommand("redis-server", "--requirepass", REDIS_PASS)
            .withExposedPorts(6379)
            .withNetwork(NETWORK)
            .withNetworkAliases("redis");

    @Container
    static final MinIOContainer MINIO = new MinIOContainer("minio/minio:RELEASE.2024-09-13T20-26-02Z")
            .withUserName(MINIO_USER)
            .withPassword(MINIO_PASS)
            .withNetwork(NETWORK)
            .withNetworkAliases("minio");

    @Container
    static final ToxiproxyContainer TOXIPROXY = new ToxiproxyContainer(
            DockerImageName.parse("ghcr.io/shopify/toxiproxy:2.12.0"))
            .withNetwork(NETWORK);

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final String runId = "ret-e2e-" + UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();
    private final List<Process> processes = new ArrayList<>();
    private final List<Path> processLogs = new ArrayList<>();

    private ToxiproxyContainer.ContainerProxy rabbitProxy;
    private ToxiproxyContainer.ContainerProxy minioProxy;
    private HttpServer fakeOllama;
    private Path root;
    private Path tempDir;
    private String gatewayBaseUrl;
    private String bearer;
    private String jdbcUrl;
    private S3Client s3;

    @BeforeAll
    void startStack() throws Exception {
        root = findRepositoryRoot();
        tempDir = Files.createTempDirectory("litetask-retention-e2e-");
        rabbitProxy = TOXIPROXY.getProxy(RABBIT, 5672);
        minioProxy = TOXIPROXY.getProxy(MINIO, 9000);
        fakeOllama = startFakeOllama();

        int corePort = freePort();
        int infraPort = freePort();
        int aiPort = freePort();
        int gatewayPort = freePort();
        jdbcUrl = POSTGRES.getJdbcUrl();

        List<String> shared = List.of(
                "--spring.cloud.nacos.discovery.enabled=false",
                "--spring.cloud.service-registry.auto-registration.enabled=false",
                "--spring.datasource.username=" + DB_USER,
                "--spring.datasource.password=" + DB_PASS,
                "--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--spring.data.redis.password=" + REDIS_PASS,
                "--spring.rabbitmq.host=" + rabbitProxy.getContainerIpAddress(),
                "--spring.rabbitmq.port=" + rabbitProxy.getProxyPort(),
                "--spring.rabbitmq.username=" + RABBIT_USER,
                "--spring.rabbitmq.password=" + RABBIT_PASS,
                "--spring.rabbitmq.virtual-host=/",
                "--management.health.mail.enabled=false",
                "--litetask.storage.type=minio-s3",
                "--litetask.storage.s3.endpoint=http://" + minioProxy.getContainerIpAddress()
                        + ":" + minioProxy.getProxyPort(),
                "--litetask.storage.s3.region=us-east-1",
                "--litetask.storage.s3.access-key=" + MINIO_USER,
                "--litetask.storage.s3.secret-key=" + MINIO_PASS,
                "--litetask.storage.s3.path-style-access=true",
                "--litetask.jwt.secret=" + JWT_SECRET,
                "--logging.level.root=WARN",
                "--logging.level.com.litetask=INFO");

        startService("core-service", corePort, shared, List.of(
                "--spring.datasource.url=" + schemaUrl("core"),
                "--litetask.outbox.job.delay=500",
                "--litetask.retention.purge.enabled=true",
                "--litetask.retention.purge.dry-run=false",
                "--litetask.retention.purge.cron=*/1 * * * * *",
                "--litetask.retention.purge.zone=UTC"));
        awaitHealth(corePort, "core-service");

        startService("infra-service", infraPort, shared, List.of(
                "--spring.datasource.url=" + schemaUrl("infra"),
                "--litetask.core-service.url=http://127.0.0.1:" + corePort,
                "--litetask.retention.object-cleanup.enabled=true",
                "--litetask.retention.object-cleanup.delay-ms=300",
                "--litetask.retention.object-cleanup.expiry-scan-ms=300",
                "--litetask.retention.object-cleanup.batch-size=10",
                "--litetask.retention.object-cleanup.max-batches-per-run=10",
                "--litetask.retention.object-cleanup.lease-duration=PT2S",
                "--litetask.retention.object-cleanup.backoff-base-ms=200",
                "--litetask.retention.object-cleanup.backoff-max-ms=1000"));
        awaitHealth(infraPort, "infra-service");

        startService("ai-service", aiPort, shared, List.of(
                "--spring.datasource.url=" + schemaUrl("ai,public"),
                "--litetask.core-service.url=http://127.0.0.1:" + corePort,
                "--litetask.infra-service.url=http://127.0.0.1:" + infraPort,
                "--spring.ai.model.chat=ollama",
                "--spring.ai.model.embedding=ollama",
                "--spring.ai.ollama.base-url=http://127.0.0.1:" + fakeOllama.getAddress().getPort(),
                "--litetask.ai.base-url=http://127.0.0.1:" + fakeOllama.getAddress().getPort() + "/v1",
                "--spring.ai.vectorstore.pgvector.initialize-schema=false",
                "--litetask.ai.rag.retry.delay-ms=500",
                "--litetask.ai.rag.operations-cleanup-delay-ms=3600000"));
        awaitHealth(aiPort, "ai-service");

        startService("gateway-service", gatewayPort, List.of(
                "--spring.cloud.nacos.discovery.enabled=false",
                "--spring.cloud.service-registry.auto-registration.enabled=false",
                "--spring.data.redis.host=" + REDIS.getHost(),
                "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                "--spring.data.redis.password=" + REDIS_PASS,
                "--litetask.jwt.secret=" + JWT_SECRET,
                "--spring.cloud.discovery.client.simple.instances.core-service[0].uri=http://127.0.0.1:" + corePort,
                "--spring.cloud.discovery.client.simple.instances.infra-service[0].uri=http://127.0.0.1:" + infraPort,
                "--spring.cloud.discovery.client.simple.instances.ai-service[0].uri=http://127.0.0.1:" + aiPort,
                "--logging.level.root=WARN",
                "--logging.level.com.litetask=INFO"), List.of());
        awaitHealth(gatewayPort, "gateway-service");

        gatewayBaseUrl = "http://127.0.0.1:" + gatewayPort;
        bearer = "Bearer " + new JwtTokenProvider(JWT_SECRET, Duration.ofHours(2).toMillis())
                .generateToken(userId, runId + "@example.test", runId);
        s3 = S3Client.builder()
                .endpointOverride(URI.create(MINIO.getS3URL()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(MINIO_USER, MINIO_PASS)))
                .forcePathStyle(true)
                .build();
        update("INSERT INTO core.user_profiles (user_id, display_name, created_at, updated_at) "
                + "VALUES (?, ?, now(), now()) ON CONFLICT (user_id) DO NOTHING", userId, runId);
    }

    @AfterAll
    void stopStack() {
        try {
            if (rabbitProxy != null) {
                rabbitProxy.setConnectionCut(false);
            }
            if (minioProxy != null) {
                minioProxy.setConnectionCut(false);
            }
            purgeRabbitQueues();
            cleanupRunObjects();
        } catch (Exception ignored) {
            // Containers are ephemeral, but cleanup is attempted explicitly as required by task G.
        }
        if (s3 != null) {
            s3.close();
        }
        for (int i = processes.size() - 1; i >= 0; i--) {
            Process process = processes.get(i);
            process.destroy();
            try {
                if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
        if (fakeOllama != null) {
            fakeOllama.stop(0);
        }
    }

    @Test
    @Order(1)
    void issueDeleteTrashRestoreRoundTripThroughGateway() throws Exception {
        Fixture f = createFixture("roundtrip");

        assertStatus(send("DELETE", "/api/v1/issues/" + f.issueId(), null), 200);
        assertStatus(send("GET", "/api/v1/issues/" + f.issueId(), null), 404);
        HttpResponse<String> trash = send("GET",
                "/api/v1/projects/" + f.projectId() + "/issues/trash?page=1&size=20", null);
        assertStatus(trash, 200);
        assertThat(trash.body()).contains(f.issueId().toString());

        assertStatus(send("POST", "/api/v1/issues/" + f.issueId() + "/restore", null), 200);
        assertStatus(send("GET", "/api/v1/issues/" + f.issueId(), null), 200);
    }

    @Test
    @Order(2)
    void issueDeleteHidesCommentFromRagAndRestoreReindexesBoth() throws Exception {
        Fixture f = createFixture("rag-restore");
        await().untilAsserted(() -> {
            assertThat(countRagSource("ISSUE", f.issueId())).isEqualTo(1);
            assertThat(countRagSource("COMMENT", f.commentId())).isEqualTo(1);
        });

        assertStatus(send("DELETE", "/api/v1/issues/" + f.issueId(), null), 200);
        await().untilAsserted(() -> {
            assertThat(countRagSource("ISSUE", f.issueId())).isZero();
            assertThat(countRagSource("COMMENT", f.commentId())).isZero();
        });

        assertStatus(send("POST", "/api/v1/issues/" + f.issueId() + "/restore", null), 200);
        await().untilAsserted(() -> {
            assertThat(countRagSource("ISSUE", f.issueId())).isEqualTo(1);
            assertThat(countRagSource("COMMENT", f.commentId())).isEqualTo(1);
        });
    }

    @Test
    @Order(3)
    void attachmentObjectSurvivesSoftDeleteAndIsDownloadableAfterRestore() throws Exception {
        Fixture f = createFixture("attachment-restore");
        UUID fileId = uploadAttachment(f, "restore");
        StoredObject object = storedObject(fileId);
        assertThat(objectExists(object)).isTrue();

        assertStatus(send("DELETE", "/api/v1/files/" + fileId, null), 200);
        assertStatus(send("GET", "/api/v1/files/" + fileId + "/download", null), 404);
        assertThat(objectExists(object)).isTrue();

        assertStatus(send("POST", "/api/v1/files/" + fileId + "/restore", null), 200);
        HttpResponse<String> download = send("GET", "/api/v1/files/" + fileId + "/download", null);
        assertThat(download.statusCode()).isIn(200, 302);
        assertThat(objectExists(object)).isTrue();
    }

    @Test
    @Order(4)
    void historicalPurgeDeadlineRemovesCoreInfraRagAndS3() throws Exception {
        Fixture f = createFixture("aggregate-purge");
        UUID fileId = uploadAttachment(f, "purge");
        StoredObject object = storedObject(fileId);
        await().untilAsserted(() -> assertThat(countRagSource("COMMENT", f.commentId())).isEqualTo(1));

        assertStatus(send("DELETE", "/api/v1/issues/" + f.issueId(), null), 200);
        update("UPDATE core.issues SET deleted_at = now() - interval '31 days', "
                + "purge_after = now() - interval '1 day' WHERE id = ?", f.issueId());

        await(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(queryInt("SELECT count(*) FROM core.issues WHERE id = ?", f.issueId())).isZero();
            assertThat(queryInt("SELECT count(*) FROM core.issue_comments WHERE issue_id = ?", f.issueId())).isZero();
            assertThat(queryInt("SELECT count(*) FROM infra.file_assets WHERE id = ?", fileId)).isZero();
            assertThat(queryInt("SELECT count(*) FROM infra.file_bindings WHERE file_id = ?", fileId)).isZero();
            assertThat(countRagSource("ISSUE", f.issueId())).isZero();
            assertThat(countRagSource("COMMENT", f.commentId())).isZero();
            assertThat(objectExists(object)).isFalse();
        });
    }

    @Test
    @Order(5)
    void rabbitOutageLeavesOutboxAndRecoveryPublishesIt() throws Exception {
        Fixture f = createFixture("outbox-retry");
        await().untilAsserted(() -> assertThat(queryInt(
                "SELECT count(*) FROM core.local_outbox_events WHERE aggregate_id = ? AND status = 'PUBLISHED'",
                f.issueId())).isGreaterThan(0));

        Toxic resetDownstream = rabbitProxy.toxics().resetPeer(
                "e2e-rabbit-reset-downstream", ToxicDirection.DOWNSTREAM, 0);
        Toxic resetUpstream = rabbitProxy.toxics().resetPeer(
                "e2e-rabbit-reset-upstream", ToxicDirection.UPSTREAM, 0);
        try {
            assertStatus(send("DELETE", "/api/v1/issues/" + f.issueId(), null), 200);
            await(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(queryInt(
                    "SELECT count(*) FROM core.local_outbox_events WHERE aggregate_id = ? "
                            + "AND event_type IN ('issue.deleted','rag.issue.delete') "
                            + "AND status IN ('PENDING','FAILED')",
                    f.issueId())).isGreaterThanOrEqualTo(1));
        } finally {
            resetDownstream.remove();
            resetUpstream.remove();
        }

        await(Duration.ofSeconds(45)).untilAsserted(() -> {
            assertThat(queryInt("SELECT count(*) FROM core.local_outbox_events WHERE aggregate_id = ? "
                    + "AND event_type IN ('issue.deleted','rag.issue.delete') AND status = 'PUBLISHED'",
                    f.issueId())).isEqualTo(2);
            assertThat(queryInt("SELECT count(*) FROM rag.resource_lifecycle_state "
                    + "WHERE resource_type = 'ISSUE' AND resource_id = ? AND state = 'DELETED'", f.issueId()))
                    .isEqualTo(1);
        });
    }

    @Test
    @Order(6)
    void s3OutageCreatesRetryTaskAndRecoveryCompletesCleanup() throws Exception {
        Fixture f = createFixture("s3-retry");
        UUID fileId = uploadAttachment(f, "retry");
        StoredObject object = storedObject(fileId);
        assertStatus(send("DELETE", "/api/v1/files/" + fileId, null), 200);
        update("UPDATE infra.file_assets SET deleted_at = now() - interval '31 days', "
                + "purge_after = now() - interval '1 day' WHERE id = ?", fileId);
        update("UPDATE infra.file_bindings SET deleted_at = now() - interval '31 days', "
                + "purge_after = now() - interval '1 day' WHERE file_id = ?", fileId);

        Toxic resetDownstream = minioProxy.toxics().resetPeer(
                "e2e-s3-reset-downstream", ToxicDirection.DOWNSTREAM, 0);
        Toxic resetUpstream = minioProxy.toxics().resetPeer(
                "e2e-s3-reset-upstream", ToxicDirection.UPSTREAM, 0);
        try {
            await(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(queryInt(
                    "SELECT count(*) FROM infra.object_cleanup_tasks WHERE file_id = ? "
                            + "AND status = 'FAILED' AND retry_count > 0", fileId)).isEqualTo(1));
        } finally {
            resetDownstream.remove();
            resetUpstream.remove();
        }

        await(Duration.ofSeconds(45)).untilAsserted(() -> {
            assertThat(queryInt("SELECT count(*) FROM infra.object_cleanup_tasks WHERE file_id = ? "
                    + "AND status = 'COMPLETED'", fileId)).isEqualTo(1);
            assertThat(queryInt("SELECT count(*) FROM infra.file_assets WHERE id = ?", fileId)).isZero();
            assertThat(queryInt("SELECT count(*) FROM infra.file_bindings WHERE file_id = ?", fileId)).isZero();
            assertThat(objectExists(object)).isFalse();
        });
    }

    private Fixture createFixture(String suffix) throws Exception {
        String unique = runId + "-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
        UUID workspaceId = responseUuid(sendJson("POST", "/api/v1/workspaces",
                Map.of("name", unique, "description", "retention e2e")), "id");
        UUID projectId = responseUuid(sendJson("POST", "/api/v1/workspaces/" + workspaceId + "/projects",
                Map.of("name", unique, "identifier", identifier(), "description", "retention e2e")), "id");
        UUID issueId = responseUuid(sendJson("POST", "/api/v1/projects/" + projectId + "/issues",
                Map.of("title", unique, "description", "cross-service retention", "priority", "HIGH")), "id");
        UUID commentId = responseUuid(sendJson("POST", "/api/v1/issues/" + issueId + "/comments",
                Map.of("content", unique + " comment", "mentionedUserIds", List.of())), "id");
        return new Fixture(workspaceId, projectId, issueId, commentId);
    }

    private UUID uploadAttachment(Fixture f, String suffix) throws Exception {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("workspaceId", f.workspaceId().toString());
        fields.put("projectId", f.projectId().toString());
        HttpResponse<String> response = sendMultipart(
                "/api/v1/issues/" + f.issueId() + "/attachments", fields,
                runId + "-" + suffix + ".txt", "text/plain",
                (runId + " attachment " + suffix).getBytes(StandardCharsets.UTF_8));
        return responseUuid(response, "fileId");
    }

    private HttpResponse<String> sendJson(String method, String path, Object body) throws Exception {
        HttpResponse<String> response = send(method, path, json.writeValueAsString(body));
        assertStatus(response, 200);
        return response;
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(gatewayBaseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", bearer);
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendMultipart(String path, Map<String, String> fields,
                                                String filename, String contentType, byte[] content) throws Exception {
        String boundary = "----LiteTask" + UUID.randomUUID();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\""
                    + field.getKey() + "\"\r\n\r\n" + field.getValue() + "\r\n");
        }
        write(out, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + filename + "\"\r\nContent-Type: " + contentType + "\r\n\r\n");
        out.write(content);
        write(out, "\r\n--" + boundary + "--\r\n");
        HttpRequest request = HttpRequest.newBuilder(URI.create(gatewayBaseUrl + path))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", bearer)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertStatus(response, 200);
        return response;
    }

    private UUID responseUuid(HttpResponse<String> response, String field) throws Exception {
        JsonNode rootNode = json.readTree(response.body());
        JsonNode value = rootNode.path("data").path(field);
        assertThat(value.isTextual())
                .as("response field data.%s in %s", field, response.body())
                .isTrue();
        return UUID.fromString(value.asText());
    }

    private void assertStatus(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode())
                .as("HTTP response body: %s", response.body())
                .isEqualTo(expected);
    }

    private int countRagSource(String sourceType, UUID sourceId) throws Exception {
        return queryInt("SELECT count(*) FROM rag.rag_records WHERE metadata->>'sourceType' = ? "
                + "AND metadata->>'sourceId' = ?", sourceType, sourceId.toString());
    }

    private StoredObject storedObject(UUID fileId) throws Exception {
        try (Connection c = connection(); PreparedStatement ps = c.prepareStatement(
                "SELECT bucket, object_key FROM infra.file_assets WHERE id = ?")) {
            ps.setObject(1, fileId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return new StoredObject(rs.getString(1), rs.getString(2));
            }
        }
    }

    private boolean objectExists(StoredObject object) {
        try {
            s3.headObject(HeadObjectRequest.builder().bucket(object.bucket()).key(object.key()).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    private int queryInt(String sql, Object... args) throws Exception {
        try (Connection c = connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private int update(String sql, Object... args) throws Exception {
        try (Connection c = connection(); PreparedStatement ps = c.prepareStatement(sql)) {
            bind(ps, args);
            return ps.executeUpdate();
        }
    }

    private Connection connection() throws Exception {
        return DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASS);
    }

    private static void bind(PreparedStatement ps, Object... args) throws Exception {
        for (int i = 0; i < args.length; i++) {
            ps.setObject(i + 1, args[i]);
        }
    }

    private void startService(String service, int port, List<String> shared, List<String> specific) throws Exception {
        Path jar = root.resolve(service).resolve("target")
                .resolve(service + "-1.0.0-SNAPSHOT.jar");
        assertThat(jar).as("package %s before running task-card-G E2E", service).exists();
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-jar");
        command.add(jar.toString());
        command.add("--server.port=" + port);
        command.addAll(shared);
        command.addAll(specific);
        Path log = tempDir.resolve(service + ".log");
        Process process = new ProcessBuilder(command)
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        processes.add(process);
        processLogs.add(log);
    }

    private void awaitHealth(int port, String service) {
        Awaitility.await(service + " health")
                .atMost(Duration.ofSeconds(75))
                .pollInterval(Duration.ofMillis(300))
                .untilAsserted(() -> {
                    Process process = processes.get(processes.size() - 1);
                    if (!process.isAlive()) {
                        throw new AssertionError(service + " exited early:\n" + tail(processLogs.get(processLogs.size() - 1)));
                    }
                    try {
                        HttpResponse<String> response = http.send(
                                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                                        .timeout(Duration.ofSeconds(2)).GET().build(),
                                HttpResponse.BodyHandlers.ofString());
                        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(service + " health wait interrupted", e);
                    } catch (IOException e) {
                        throw new AssertionError(service + " health endpoint is not ready", e);
                    }
                });
    }

    private HttpServer startFakeOllama() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handleFakeOllama);
        server.start();
        return server;
    }

    private void handleFakeOllama(HttpExchange exchange) throws IOException {
        try {
            JsonNode request = json.readTree(exchange.getRequestBody());
            String path = exchange.getRequestURI().getPath();
            String response;
            if (path.endsWith("/api/tags")) {
                response = "{\"models\":[{\"name\":\"gemma4-e2b-128k:latest\"},"
                        + "{\"name\":\"nomic-embed-text:latest\"}]}";
            } else if (path.endsWith("/api/embed")) {
                int count = request.path("input").isArray() ? request.path("input").size() : 1;
                List<List<Double>> embeddings = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    embeddings.add(vector());
                }
                response = json.writeValueAsString(Map.of(
                        "model", "nomic-embed-text", "embeddings", embeddings,
                        "total_duration", 1, "load_duration", 1, "prompt_eval_count", count));
            } else if (path.endsWith("/api/embeddings")) {
                response = json.writeValueAsString(Map.of("embedding", vector()));
            } else {
                response = "{\"model\":\"stub\",\"message\":{\"role\":\"assistant\",\"content\":\"stub\"},\"done\":true}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static List<Double> vector() {
        List<Double> values = new ArrayList<>(768);
        for (int i = 0; i < 768; i++) {
            values.add(i == 0 ? 1.0 : 0.0);
        }
        return values;
    }

    private void cleanupRunObjects() {
        if (s3 == null) {
            return;
        }
        for (String bucket : List.of("litetask-attachments", "litetask-rag-documents", "litetask-temp",
                "litetask-icons", "litetask-avatars", "litetask-exports")) {
            try {
                var objects = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).build()).contents();
                objects.stream().filter(o -> o.key().contains(runId)).forEach(o -> s3.deleteObject(
                        DeleteObjectRequest.builder().bucket(bucket).key(o.key()).build()));
            } catch (S3Exception ignored) {
                // Bucket may not have been created if a service failed before its initializer.
            }
        }
    }

    private void purgeRabbitQueues() throws Exception {
        String auth = "Basic " + Base64.getEncoder().encodeToString(
                (RABBIT_USER + ":" + RABBIT_PASS).getBytes(StandardCharsets.UTF_8));
        URI queuesUri = URI.create("http://" + RABBIT.getHost() + ":" + RABBIT.getMappedPort(15672)
                + "/api/queues/%2F");
        HttpResponse<String> queues = http.send(HttpRequest.newBuilder(queuesUri).header("Authorization", auth)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        if (queues.statusCode() != 200) {
            return;
        }
        for (JsonNode queue : json.readTree(queues.body())) {
            String name = URLEncoder.encode(queue.path("name").asText(), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            http.send(HttpRequest.newBuilder(URI.create(queuesUri + "/" + name + "/contents"))
                    .header("Authorization", auth).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        }
    }

    private String schemaUrl(String schema) {
        return jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?")
                + "currentSchema=" + schema + "&stringtype=unspecified";
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String identifier() {
        return "E" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
    }

    private static Path findRepositoryRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            if (Files.isDirectory(current.resolve("gateway-service"))
                    && Files.isDirectory(current.resolve("retention-e2e"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Could not locate litetask-backend repository root");
    }

    private static String tail(Path log) {
        try {
            List<String> lines = Files.readAllLines(log);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 80), lines.size()));
        } catch (IOException e) {
            return "<log unavailable: " + e + ">";
        }
    }

    private static void write(ByteArrayOutputStream out, String value) throws IOException {
        out.write(value.getBytes(StandardCharsets.UTF_8));
    }

    private AwaitilityCondition await() {
        return new AwaitilityCondition(Duration.ofSeconds(40));
    }

    private AwaitilityCondition await(Duration duration) {
        return new AwaitilityCondition(duration);
    }

    private static final class AwaitilityCondition {
        private final Duration duration;

        private AwaitilityCondition(Duration duration) {
            this.duration = duration;
        }

        private void untilAsserted(org.awaitility.core.ThrowingRunnable assertion) {
            Awaitility.await().atMost(duration).pollInterval(Duration.ofMillis(250)).untilAsserted(assertion);
        }
    }

    private record Fixture(UUID workspaceId, UUID projectId, UUID issueId, UUID commentId) {
    }

    private record StoredObject(String bucket, String key) {
    }
}
