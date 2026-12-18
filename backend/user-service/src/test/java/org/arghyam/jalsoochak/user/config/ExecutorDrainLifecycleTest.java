package org.arghyam.jalsoochak.user.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ExecutorDrainLifecycle")
class ExecutorDrainLifecycleTest {

    private final ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();

    @AfterEach
    void tearDown() {
        pool.shutdown();
    }

    @Test
    @DisplayName("stops after the web server and before Kafka's producer factory closes its producer")
    void phaseSitsBetweenWebServerStopAndKafkaProducerClose() {
        // The web server stops one step (1024) below its graceful-shutdown phase.
        int webServerStopPhase = WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE - 1024;
        int producerFactoryPhase = new DefaultKafkaProducerFactory<>(Map.of()).getPhase();

        assertThat(ExecutorDrainLifecycle.PHASE).isLessThan(webServerStopPhase).isGreaterThan(producerFactoryPhase);
    }

    @Test
    @DisplayName("runs every queued task before stop returns")
    void runsQueuedTasksBeforeStopReturns() {
        initialiseSingleThreaded();
        AtomicInteger ran = new AtomicInteger();
        for (int i = 0; i < 20; i++) {
            pool.execute(() -> {
                sleep(10);
                ran.incrementAndGet();
            });
        }
        ExecutorDrainLifecycle drain = new ExecutorDrainLifecycle("test", pool, Duration.ofSeconds(5));
        drain.start();

        drain.stop();

        assertThat(ran).hasValue(20);
        assertThat(pool.getThreadPoolExecutor().isTerminated()).isTrue();
        assertThat(drain.isRunning()).isFalse();
    }

    @Test
    @DisplayName("abandons queued tasks and interrupts running ones once the timeout passes")
    void abandonsWorkAfterTimeout() throws InterruptedException {
        initialiseSingleThreaded();
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicBoolean queuedRan = new AtomicBoolean();
        pool.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        });
        pool.execute(() -> queuedRan.set(true));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        new ExecutorDrainLifecycle("test", pool, Duration.ofMillis(100)).stop();

        assertThat(pool.getThreadPoolExecutor().awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted).isTrue();
        assertThat(queuedRan).isFalse();
    }

    private void initialiseSingleThreaded() {
        pool.setCorePoolSize(1);
        pool.setMaxPoolSize(1);
        pool.initialize();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
