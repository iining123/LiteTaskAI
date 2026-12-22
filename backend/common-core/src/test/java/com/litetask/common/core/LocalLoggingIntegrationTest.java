package com.litetask.common.core;

import com.litetask.common.core.thread.AsyncConfig;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.test.context.ActiveProfiles;

import java.io.File;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
    classes = LocalLoggingIntegrationTest.TestApplication.class,
    properties = {
        "spring.application.name=test-service",
        "logging.file.path=${java.io.tmpdir}/litetask-logs",
        "spring.main.allow-bean-definition-overriding=true"
    },
    webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@ActiveProfiles("local")
public class LocalLoggingIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(LocalLoggingIntegrationTest.class);

    @Autowired
    private AsyncService asyncService;

    @org.springframework.boot.autoconfigure.SpringBootApplication
    static class TestApplication {
        @Bean
        public AsyncService asyncService() {
            return new AsyncService();
        }
    }

    @Service
    public static class AsyncService {
        @Async
        public CompletableFuture<String> getTraceIdInAsync() {
            return CompletableFuture.completedFuture(MDC.get("traceId"));
        }
    }

    @Test
    public void testMdcPropagationInAsync() throws Exception {
        String traceId = UUID.randomUUID().toString();
        MDC.put("traceId", traceId);

        CompletableFuture<String> future = asyncService.getTraceIdInAsync();
        String asyncTraceId = future.get();

        assertEquals(traceId, asyncTraceId, "traceId should be propagated to async thread");
        MDC.clear();
    }

    @Test
    public void testLogFilesGenerated() throws Exception {
        String traceId = UUID.randomUUID().toString();
        MDC.put("traceId", traceId);
        
        log.info("This is an info log");
        log.error("This is an error log");
        
        // Wait a little bit for logs to flush
        Thread.sleep(500);

        File appLog = new File(System.getProperty("java.io.tmpdir") + "/litetask-logs/application.log");
        File errLog = new File(System.getProperty("java.io.tmpdir") + "/litetask-logs/error.log");

        assertTrue(appLog.exists(), "application.log should be generated");
        assertTrue(errLog.exists(), "error.log should be generated");

        String appLogContent = Files.readString(appLog.toPath());
        String errLogContent = Files.readString(errLog.toPath());

        assertTrue(appLogContent.contains("This is an info log"), "application.log should contain info log");
        assertTrue(appLogContent.contains("This is an error log"), "application.log should contain error log");
        
        assertFalse(errLogContent.contains("This is an info log"), "error.log should NOT contain info log");
        assertTrue(errLogContent.contains("This is an error log"), "error.log should contain error log");
        
        MDC.clear();
    }
}
