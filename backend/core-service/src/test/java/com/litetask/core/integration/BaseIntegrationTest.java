package com.litetask.core.integration;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Base class for core-service Spring integration tests backed by a Testcontainers PostgreSQL.
 *
 * <p><b>Singleton container.</b> The {@link PostgreSQLContainer} is started ONCE per JVM (in a
 * static initializer) and kept until JVM exit. It is intentionally NOT annotated
 * {@code @Container}: with {@code @Testcontainers} managing a {@code static @Container} field, the
 * extension stops the container after each subclass's {@code afterAll} and the next subclass's
 * {@code beforeAll} restarts it on a <i>different</i> port - but Spring reuses the cached
 * ApplicationContext (whose {@code spring.datasource.url} was bound to the first port via
 * {@link DynamicPropertySource}), so every subclass after the first failed with
 * {@code Connection refused}. The singleton keeps the same port for the whole JVM, so the cached
 * context stays valid across all subclasses.
 *
 * <p>{@code @Testcontainers(disabledWithoutDocker = true)} still skips these tests on a host
 * without Docker; the static initializer guards {@code start()} so a no-Docker environment does
 * not crash class loading before that skip is applied (postgres stays {@code null} and the
 * property source registers nothing).
 *
 * <p>Mirrors CoreApplicationTests: this base mocks RedisTemplate (no broker in the test env), so
 * exclude RedisAutoConfiguration. Otherwise RedisRepositoriesAutoConfiguration stays active (it is
 * @ConditionalOnBean(RedisConnectionFactory), which the real autoconfig still creates) and builds
 * 'redisKeyValueAdapter' off the mocked template's null connection factory, failing context load
 * with "ConnectionFactory must not be null". No @RedisHash repositories exist, so dropping Redis
 * repository support here has no effect on the mapper assertions.
 *
 * <p>RabbitAutoConfiguration is excluded too so these mapper/service integration tests do not
 * require a live RabbitMQ broker: core's attachment listener uses a dedicated (custom)
 * SimpleRabbitListenerContainerFactory that ignores spring.rabbitmq.listener.simple.auto-startup, so
 * without this exclusion its container starts during refresh and forces a broker connection
 * (failing when the dev broker is down or its credentials differ). Excluding the autoconfig means
 * no @EnableRabbit, so no listener endpoints are registered and no connection is attempted. None of
 * these integration tests exercise messaging, so this has no effect on their assertions.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration"
})
public abstract class BaseIntegrationTest {

    private static final PostgreSQLContainer<?> postgres = startContainerIfAvailable();

    private static PostgreSQLContainer<?> startContainerIfAvailable() {
        try {
            DockerClientFactory.instance().client();
        } catch (Throwable t) {
            // No Docker available; @Testcontainers(disabledWithoutDocker = true) will skip the tests.
            return null;
        }
        PostgreSQLContainer<?> container = new PostgreSQLContainer<>("postgres:15-alpine")
                .withDatabaseName("litetask_backend")
                .withUsername("litetask")
                .withPassword("litetask_test")
                .withUrlParam("currentSchema", "core")
                .withUrlParam("stringtype", "unspecified");
        container.start();
        return container;
    }

    @MockBean
    protected org.springframework.amqp.rabbit.core.RabbitTemplate rabbitTemplate;

    @MockBean
    protected RedisTemplate<String, Object> redisTemplate;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        if (postgres == null) {
            return;
        }
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.schemas", () -> "core");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.flyway.baseline-on-migrate", () -> "true");
        registry.add("spring.cloud.nacos.discovery.enabled", () -> "false");
        registry.add("spring.cloud.discovery.enabled", () -> "false");
    }
}
