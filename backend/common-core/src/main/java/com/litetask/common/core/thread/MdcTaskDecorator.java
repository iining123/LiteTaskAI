package com.litetask.common.core.thread;

import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * {@link TaskDecorator} that propagates the submitting thread's MDC context to the worker
 * thread for the duration of a task.
 *
 * <p>The current MDC context map is captured at decoration time and restored on the worker
 * thread before the task runs. A {@code finally} block then restores the worker thread's
 * previous MDC context, so no context leaks into subsequent tasks and the captured context
 * never outlives the task. When the captured context is null or empty the worker's MDC is
 * cleared instead.
 */
public class MdcTaskDecorator implements TaskDecorator {

    /**
     * Wraps {@code runnable} to run under the captured MDC context and restore the worker's
     * prior context afterwards.
     *
     * @param runnable the task to decorate
     * @return a wrapper that applies MDC capture/restore around the original task
     */
    @Override
    public Runnable decorate(Runnable runnable) {
        Map<String, String> capturedContext = MDC.getCopyOfContextMap();
        return () -> {
            Map<String, String> previousContext = MDC.getCopyOfContextMap();
            try {
                if (capturedContext == null || capturedContext.isEmpty()) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(capturedContext);
                }
                runnable.run();
            } finally {
                if (previousContext == null || previousContext.isEmpty()) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previousContext);
                }
            }
        };
    }
}
