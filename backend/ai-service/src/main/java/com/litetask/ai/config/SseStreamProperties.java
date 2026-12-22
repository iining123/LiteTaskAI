package com.litetask.ai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration for the M11 SSE streaming endpoint.
 * <p>
 * Property prefix: {@code litetask.ai.sse}. Lives in ai-service rather than common-ai because
 * SSE concurrency is a service-level concern; other consumers of common-ai do not need it.
 */
@Data
@ConfigurationProperties(prefix = "litetask.ai.sse")
public class SseStreamProperties {

    /**
     * Hard ceiling for an SSE stream. After this we time the emitter out and let the
     * onTimeout callback release Redis concurrency / dispose the upstream subscription.
     */
    private Duration timeout = Duration.ofSeconds(120);

    /**
     * Maximum number of concurrent SSE streams per user. Reserved with a Redis counter that
     * is decremented in onCompletion / onTimeout / onError so a crashed client cannot leak
     * a slot indefinitely.
     */
    private int maxConcurrentPerUser = 2;

    /**
     * Maximum number of concurrent SSE streams per workspace. Set to {@code 0} to disable
     * the workspace-level cap. Only enforced when the request carries a workspace id.
     */
    private int maxConcurrentPerWorkspace = 8;

    /**
     * Maximum number of concurrent SSE streams per project. Set to {@code 0} to disable
     * the project-level cap. Only enforced when the request carries a project id.
     */
    private int maxConcurrentPerProject = 4;

    /**
     * TTL applied to the per-user / per-workspace / per-project concurrency counters
     * after each increment. Acts as a safety net so a process death between increment
     * and decrement still self-heals.
     */
    private Duration concurrencyTtl = Duration.ofMinutes(10);
}
