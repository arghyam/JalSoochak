package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CountingRejectedExecutionHandler")
class CountingRejectedExecutionHandlerTest {

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final AtomicBoolean fullPolicyApplied = new AtomicBoolean();
    private final AtomicBoolean shutdownPolicyApplied = new AtomicBoolean();
    private final RejectedExecutionHandler whenFull = (task, executor) -> fullPolicyApplied.set(true);
    private final RejectedExecutionHandler whenShutdown = (task, executor) -> shutdownPolicyApplied.set(true);
    private final CountingRejectedExecutionHandler handler =
            new CountingRejectedExecutionHandler("testExecutor", whenFull, whenShutdown, meterRegistry);

    @Test
    void countsAFullQueueAndAppliesTheFullQueuePolicy() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());

        handler.rejectedExecution(() -> { }, pool);

        assertThat(count("queue_full")).isEqualTo(1.0);
        assertThat(count("shutdown")).isZero();
        assertThat(fullPolicyApplied).isTrue();
        assertThat(shutdownPolicyApplied).isFalse();
        pool.shutdown();
    }

    @Test
    void countsAShutDownExecutorAndAppliesTheShutdownPolicy() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());
        pool.shutdown();

        handler.rejectedExecution(() -> { }, pool);

        assertThat(count("shutdown")).isEqualTo(1.0);
        assertThat(count("queue_full")).isZero();
        assertThat(shutdownPolicyApplied).isTrue();
        assertThat(fullPolicyApplied).isFalse();
    }

    @Test
    @DisplayName("a pool shut down after the check still gets the full-queue policy it was counted under")
    void checksShutdownOnce() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            private final AtomicInteger checks = new AtomicInteger();

            @Override
            public boolean isShutdown() {
                return checks.getAndIncrement() > 0;
            }
        };

        handler.rejectedExecution(() -> { }, pool);

        assertThat(count("queue_full")).isEqualTo(1.0);
        assertThat(fullPolicyApplied).isTrue();
        assertThat(shutdownPolicyApplied).isFalse();
    }

    @Test
    void runOnCallerRunsTheTaskEvenOnAShutDownPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());
        pool.shutdown();
        AtomicBoolean ran = new AtomicBoolean();

        CountingRejectedExecutionHandler.RUN_ON_CALLER.rejectedExecution(() -> ran.set(true), pool);

        assertThat(ran).isTrue();
    }

    private double count(String reason) {
        return meterRegistry.get(CountingRejectedExecutionHandler.METRIC)
                .tag("name", "testExecutor").tag("reason", reason).counter().count();
    }
}
