package com.litetask.common.core.thread;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;

import java.util.concurrent.Executor;

@Configuration
@EnableAsync
/**
 * Spring {@link AsyncConfigurer} enabling {@code @Async} execution and providing the
 * application-wide executor.
 *
 * <p>The executor is built by {@link MdcThreadPoolTaskExecutorFactory}, so every asynchronous
 * task inherits the submitting thread's MDC context (e.g. trace IDs). Pool sizing is derived
 * from {@link Runtime#availableProcessors()}: core pool equals that count, max pool is twice
 * it, and the work queue holds up to 1000 tasks.
 */
public class AsyncConfig implements AsyncConfigurer {

    /**
     * Supplies the executor used for {@code @Async} methods.
     *
     * @return a thread-pool executor sized from the available processors, with MDC context
     *     propagated to worker threads via {@link MdcTaskDecorator}
     */
    @Override
    public Executor getAsyncExecutor() {
        return MdcThreadPoolTaskExecutorFactory.create(
                Runtime.getRuntime().availableProcessors(),
                Runtime.getRuntime().availableProcessors() * 2,
                1000,
                "async-exec-"
        );
    }
}
