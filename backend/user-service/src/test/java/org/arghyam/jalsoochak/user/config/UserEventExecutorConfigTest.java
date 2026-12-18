package org.arghyam.jalsoochak.user.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UserEventExecutorConfig")
class UserEventExecutorConfigTest {

    private final UserEventExecutorConfig config = new UserEventExecutorConfig();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ThreadPoolTaskExecutor pool = config.userEventExecutor(meterRegistry);
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        pool.shutdown();
    }

    @Test
    void isABoundedNamedPool() {
        pool.initialize();

        assertThat(pool.getCorePoolSize()).isEqualTo(4);
        assertThat(pool.getMaxPoolSize()).isEqualTo(4);
        assertThat(pool.getQueueCapacity()).isEqualTo(100);
        assertThat(pool.getThreadNamePrefix()).isEqualTo("user-events-");
    }

    @Test
    @DisplayName("a full queue publishes on the caller's thread and counts it")
    void fullQueueRunsOnCallerAndCounts() {
        pool.initialize();
        for (int i = 0; i < pool.getMaxPoolSize() + pool.getQueueCapacity(); i++) {
            pool.execute(this::awaitRelease);
        }
        AtomicReference<Thread> ranOn = new AtomicReference<>();

        pool.execute(() -> ranOn.set(Thread.currentThread()));

        assertThat(ranOn.get()).isSameAs(Thread.currentThread());
        assertThat(rejected("queue_full")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("once drained, a task is dropped and counted")
    void drainedExecutorDropsAndCounts() {
        pool.initialize();
        config.userEventExecutorDrain(pool).stop();
        AtomicBoolean ran = new AtomicBoolean();

        pool.execute(() -> ran.set(true));

        assertThat(ran).isFalse();
        assertThat(rejected("shutdown")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a task counted as queue_full still runs if the drain shuts the pool down meanwhile")
    void queueFullTaskRunsEvenIfShutDownMeanwhile() {
        pool.initialize();
        AtomicBoolean ran = new AtomicBoolean();

        pool.getThreadPoolExecutor().getRejectedExecutionHandler()
                .rejectedExecution(() -> ran.set(true), shutDownAfterFirstCheck());

        assertThat(ran).isTrue();
        assertThat(rejected("queue_full")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("closing the context runs the queued events before the executor shuts down")
    void closingTheContextRunsQueuedEvents() {
        AtomicInteger published = new AtomicInteger();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
            context.register(UserEventExecutorConfig.class);
            context.refresh();
            ThreadPoolTaskExecutor executor =
                    context.getBean(UserEventExecutorConfig.USER_EVENT_EXECUTOR, ThreadPoolTaskExecutor.class);
            for (int i = 0; i < 50; i++) {
                executor.execute(() -> {
                    sleep(5);
                    published.incrementAndGet();
                });
            }
        }

        assertThat(published).hasValue(50);
    }

    /** Reports running at the first check and shut down after it, as when the drain shuts it down in between. */
    private static ThreadPoolExecutor shutDownAfterFirstCheck() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>()) {
            private final AtomicInteger checks = new AtomicInteger();

            @Override
            public boolean isShutdown() {
                return checks.getAndIncrement() > 0;
            }
        };
    }

    private double rejected(String reason) {
        return meterRegistry.get(UserEventExecutorConfig.REJECTED_METRIC)
                .tag("name", UserEventExecutorConfig.USER_EVENT_EXECUTOR).tag("reason", reason).counter().count();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void awaitRelease() {
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
