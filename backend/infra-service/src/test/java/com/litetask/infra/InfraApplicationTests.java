package com.litetask.infra;

import com.litetask.infra.integration.InfraIntegrationTestBase;
import org.junit.jupiter.api.Test;

/**
 * Verifies the Spring application context starts against real PostgreSQL (Flyway V1/V2/V3) and a
 * real RabbitMQ broker — exercising the {@code @RabbitListener} containers, retry/DLQ topology, and
 * the Mail/MyBatis-Plus wiring. Disabled automatically when Docker is unavailable.
 */
class InfraApplicationTests extends InfraIntegrationTestBase {

    @Test
    void contextLoads() {
        // Context boots with a live broker: listener containers start, queues/bindings/DLQs are
        // declared, and the V3 idempotency unique indexes are applied by Flyway.
    }
}
