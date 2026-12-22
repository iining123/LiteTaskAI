package com.litetask.common.core.thread;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Factory for {@link ThreadPoolTaskExecutor} instances that propagate MDC context to worker
 * threads.
 *
 * <p>Each created executor applies an {@link MdcTaskDecorator}, so logging context captured on
 * the submitting thread (trace IDs, request IDs) remains visible inside the task. Its rejection
 * handler is {@link ThreadPoolExecutor.CallerRunsPolicy}: when the queue is full and all threads
 * are busy, the task runs on the submitting thread instead of being rejected.
 */
public class MdcThreadPoolTaskExecutorFactory {

    /**
     * Creates and initializes an MDC-propagating {@link ThreadPoolTaskExecutor}.
     *
     * @param corePoolSize     the number of threads kept alive even when idle
     * @param maxPoolSize      the maximum number of threads to allow
     * @param queueCapacity    capacity of the work queue before additional threads are spawned
     * @param threadNamePrefix prefix applied to worker thread names
     * @return an initialized executor configured as described
     */
    public static ThreadPoolTaskExecutor create(int corePoolSize, int maxPoolSize, int queueCapacity, String threadNamePrefix) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setTaskDecorator(new MdcTaskDecorator());
        executor.initialize();
        return executor;
    }
}
