package org.arghyam.jalsoochak.user.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

@Slf4j
@Configuration
public class UserEventExecutorConfig {

    public static final String USER_EVENT_EXECUTOR = "userEventExecutor";
    static final String REJECTED_METRIC = "executor.rejected";
    /** With the 15s web drain this fits Kubernetes' default 30s grace period: docs/deployment-sizing.md. */
    static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Publishes onboarding events off the committing thread. A task holds one upload chunk's events (up to
     * 1,000 operators), so the queue holds up to 100,000. A full queue publishes on the caller's thread
     * rather than drop the events.
     */
    @Bean(name = USER_EVENT_EXECUTOR)
    public ThreadPoolTaskExecutor userEventExecutor(MeterRegistry meterRegistry) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("user-events-");
        executor.setRejectedExecutionHandler(countThenRunOnCaller(meterRegistry));
        // Keep taking tasks while in-flight requests finish; userEventExecutorDrain then drains the queue.
        executor.setAcceptTasksAfterContextClose(true);
        // Stopping an executor first stops the drain that depends on it, so the default phase
        // (Integer.MAX_VALUE) would drain before the web drain.
        executor.setPhase(ExecutorDrainLifecycle.PHASE);
        return executor;
    }

    @Bean
    public ExecutorDrainLifecycle userEventExecutorDrain(
            @Qualifier(USER_EVENT_EXECUTOR) ThreadPoolTaskExecutor userEventExecutor) {
        return new ExecutorDrainLifecycle(USER_EVENT_EXECUTOR, userEventExecutor, DRAIN_TIMEOUT);
    }

    /** Counts each rejection in {@value #REJECTED_METRIC}, tagged {@code queue_full} or {@code shutdown}. */
    private static RejectedExecutionHandler countThenRunOnCaller(MeterRegistry meterRegistry) {
        Counter queueFull = rejectedCounter(meterRegistry, "queue_full");
        Counter shutdown = rejectedCounter(meterRegistry, "shutdown");
        RejectedExecutionHandler callerRuns = new ThreadPoolExecutor.CallerRunsPolicy();
        return (task, pool) -> {
            if (pool.isShutdown()) {
                shutdown.increment();
                log.error("{} is shut down; onboarding events dropped", USER_EVENT_EXECUTOR);
            } else {
                queueFull.increment();
                log.warn("{} is full (active={}, queued={}); publishing on the caller's thread",
                        USER_EVENT_EXECUTOR, pool.getActiveCount(), pool.getQueue().size());
            }
            callerRuns.rejectedExecution(task, pool);
        };
    }

    private static Counter rejectedCounter(MeterRegistry meterRegistry, String reason) {
        return Counter.builder(REJECTED_METRIC)
                .description("Tasks an executor rejected")
                .tag("name", USER_EVENT_EXECUTOR)
                .tag("reason", reason)
                .register(meterRegistry);
    }
}
