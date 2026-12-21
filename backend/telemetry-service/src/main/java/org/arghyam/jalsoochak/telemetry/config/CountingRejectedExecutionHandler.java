package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Counts and logs each task an executor turns away, then hands it to {@code whenFull} or
 * {@code whenShutdown}, decided by one shutdown check. The counter is {@value #METRIC}, tagged with the
 * executor's bean name and the reason: {@code queue_full}, or {@code shutdown} once
 * {@link ExecutorDrainLifecycle} has drained the executor.
 */
@Slf4j
public class CountingRejectedExecutionHandler implements RejectedExecutionHandler {

    static final String METRIC = "executor.rejected";

    /**
     * Runs the task on the caller's thread. Unlike {@code CallerRunsPolicy}, it doesn't check shutdown
     * again, so a task counted as {@code queue_full} is never dropped.
     */
    static final RejectedExecutionHandler RUN_ON_CALLER = (task, executor) -> task.run();

    private final String executorName;
    private final RejectedExecutionHandler whenFull;
    private final RejectedExecutionHandler whenShutdown;
    private final Counter queueFull;
    private final Counter shutdown;

    public CountingRejectedExecutionHandler(String executorName, RejectedExecutionHandler whenFull,
                                            RejectedExecutionHandler whenShutdown, MeterRegistry meterRegistry) {
        this.executorName = executorName;
        this.whenFull = whenFull;
        this.whenShutdown = whenShutdown;
        this.queueFull = counter(meterRegistry, executorName, "queue_full");
        this.shutdown = counter(meterRegistry, executorName, "shutdown");
    }

    @Override
    public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
        if (executor.isShutdown()) {
            shutdown.increment();
            log.error("{} is shut down; task not run", executorName);
            whenShutdown.rejectedExecution(task, executor);
            return;
        }
        queueFull.increment();
        log.warn("{} is full (active={}, queued={})", executorName,
                executor.getActiveCount(), executor.getQueue().size());
        whenFull.rejectedExecution(task, executor);
    }

    private static Counter counter(MeterRegistry meterRegistry, String executorName, String reason) {
        return Counter.builder(METRIC)
                .description("Tasks an executor rejected")
                .tag("name", executorName)
                .tag("reason", reason)
                .register(meterRegistry);
    }
}
