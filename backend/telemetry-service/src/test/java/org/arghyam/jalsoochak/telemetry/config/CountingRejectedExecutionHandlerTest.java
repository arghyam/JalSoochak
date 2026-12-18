package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CountingRejectedExecutionHandler")
class CountingRejectedExecutionHandlerTest {

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final AtomicBoolean policyApplied = new AtomicBoolean();
    private final RejectedExecutionHandler policy = (task, executor) -> policyApplied.set(true);
    private final CountingRejectedExecutionHandler handler =
            new CountingRejectedExecutionHandler("testExecutor", policy, meterRegistry);

    @Test
    void countsAFullQueueAndAppliesThePolicy() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());

        handler.rejectedExecution(() -> { }, pool);

        assertThat(count("queue_full")).isEqualTo(1.0);
        assertThat(count("shutdown")).isZero();
        assertThat(policyApplied).isTrue();
        pool.shutdown();
    }

    @Test
    void countsAShutDownExecutorAndAppliesThePolicy() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new SynchronousQueue<>());
        pool.shutdown();

        handler.rejectedExecution(() -> { }, pool);

        assertThat(count("shutdown")).isEqualTo(1.0);
        assertThat(count("queue_full")).isZero();
        assertThat(policyApplied).isTrue();
    }

    private double count(String reason) {
        return meterRegistry.get(CountingRejectedExecutionHandler.METRIC)
                .tag("name", "testExecutor").tag("reason", reason).counter().count();
    }
}
