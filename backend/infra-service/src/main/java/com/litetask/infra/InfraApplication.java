package com.litetask.infra;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Boot entry point for infra-service: file upload/download, notifications, SMTP email,
 * issue-export orchestration and Project Document management that feeds the ai-service RAG index.
 * Launches the embedded server and component-scans the {@code com.litetask.infra} package.
 */
@SpringBootApplication
public class InfraApplication {
    public static void main(String[] args) {
        SpringApplication.run(InfraApplication.class, args);
    }
}
