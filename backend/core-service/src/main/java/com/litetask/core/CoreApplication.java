package com.litetask.core;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Bootstrap entry point of the core-service microservice - the main business service owning
 * Workspace/Project/Issue/Comment/UserProfile and permissions. A plain {@code @SpringBootApplication}
 * that starts the Spring context; component scanning picks up the layered config, controllers,
 * application services, domain services and infrastructure beans. Scheduling is enabled transitively
 * via the {@code @EnableScheduling} on {@link com.litetask.core.application.outbox.OutboxPublisherJob}.
 */
@SpringBootApplication
public class CoreApplication {
    public static void main(String[] args) {
        SpringApplication.run(CoreApplication.class, args);
    }
}
