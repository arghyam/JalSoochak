package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The two bounded thread pools behind telemetry's background work: the WhatsApp contact sync and the
 * Kafka event publisher. Both are queue-bounded on purpose — an unbounded queue would let a WhatsApp
 * provider or broker outage accumulate work until the service runs out of memory.
 */
@DisplayName("AsyncConfig")
class AsyncConfigTest {

    private final AsyncConfig config = new AsyncConfig();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final List<ThreadPoolTaskExecutor> pools = new ArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        pools.forEach(ThreadPoolTaskExecutor::shutdown);
    }

    @Test
    void whatsAppSyncExecutorIsABoundedPool() {
        ThreadPoolTaskExecutor pool = initialised(config.whatsAppSyncExecutor(meterRegistry));

        assertThat(pool.getCorePoolSize()).isEqualTo(2);
        assertThat(pool.getMaxPoolSize()).isEqualTo(4);
        assertThat(pool.getQueueCapacity()).isEqualTo(200);
        assertThat(pool.getThreadNamePrefix()).isEqualTo("whatsapp-sync-");
    }

    @Test
    void kafkaPublisherExecutorIsABoundedPool() {
        ThreadPoolTaskExecutor pool = initialised(config.kafkaPublisherExecutor(meterRegistry));

        assertThat(pool.getCorePoolSize()).isEqualTo(2);
        assertThat(pool.getMaxPoolSize()).isEqualTo(4);
        assertThat(pool.getQueueCapacity()).isEqualTo(500);
        assertThat(pool.getThreadNamePrefix()).isEqualTo("kafka-pub-");
    }

    @Test
    void whatsAppSyncExecutorActuallyRunsSubmittedWork() throws InterruptedException {
        ThreadPoolTaskExecutor pool = initialised(config.whatsAppSyncExecutor(meterRegistry));
        CountDownLatch ran = new CountDownLatch(1);

        pool.execute(ran::countDown);

        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void theTwoPoolsAreIndependentInstances() {
        // A stalled WhatsApp sync must not be able to starve Kafka publishing, or vice versa.
        assertThat(config.whatsAppSyncExecutor(meterRegistry))
                .isNotSameAs(config.kafkaPublisherExecutor(meterRegistry));
    }

    @Test
    @DisplayName("a full WhatsApp sync queue rejects the image back to the webhook and counts it")
    void fullWhatsAppSyncQueueRejectsAndCounts() {
        ThreadPoolTaskExecutor pool = initialised(config.whatsAppSyncExecutor(meterRegistry));
        fill(pool);

        assertThatThrownBy(() -> pool.execute(() -> { })).isInstanceOf(TaskRejectedException.class);
        assertThat(rejected(AsyncConfig.WHATSAPP_SYNC_EXECUTOR, "queue_full")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a full Kafka publisher queue publishes on the caller's thread and counts it")
    void fullKafkaPublisherQueueRunsOnCallerAndCounts() {
        ThreadPoolTaskExecutor pool = initialised(config.kafkaPublisherExecutor(meterRegistry));
        fill(pool);
        AtomicReference<Thread> ranOn = new AtomicReference<>();

        pool.execute(() -> ranOn.set(Thread.currentThread()));

        assertThat(ranOn.get()).isSameAs(Thread.currentThread());
        assertThat(rejected(AsyncConfig.KAFKA_PUBLISHER_EXECUTOR, "queue_full")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a Kafka publish counted as queue_full still runs if the drain shuts the pool down meanwhile")
    void kafkaPublisherRunsAQueueFullTaskEvenIfShutDownMeanwhile() {
        ThreadPoolTaskExecutor pool = initialised(config.kafkaPublisherExecutor(meterRegistry));
        AtomicBoolean ran = new AtomicBoolean();

        pool.getThreadPoolExecutor().getRejectedExecutionHandler()
                .rejectedExecution(() -> ran.set(true), shutDownAfterFirstCheck());

        assertThat(ran).isTrue();
        assertThat(rejected(AsyncConfig.KAFKA_PUBLISHER_EXECUTOR, "queue_full")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("the drain lifecycle drains WhatsApp sync before the Kafka publisher, whose events it queues")
    void drainsWhatsAppSyncBeforeKafkaPublisher() throws InterruptedException {
        ThreadPoolTaskExecutor whatsAppSync = initialised(config.whatsAppSyncExecutor(meterRegistry));
        ThreadPoolTaskExecutor kafkaPublisher = initialised(config.kafkaPublisherExecutor(meterRegistry));
        CountDownLatch published = new CountDownLatch(1);
        whatsAppSync.execute(() -> {
            await(release);
            kafkaPublisher.execute(published::countDown);
        });
        ExecutorDrainLifecycle drain = config.asyncExecutorDrain(whatsAppSync, kafkaPublisher);
        drain.start();

        release.countDown();
        drain.stop();

        assertThat(published.await(0, TimeUnit.SECONDS)).isTrue();
        assertThat(rejected(AsyncConfig.KAFKA_PUBLISHER_EXECUTOR, "shutdown")).isZero();
    }

    @Test
    @DisplayName("closing the context runs the queued events before the executors shut down")
    void closingTheContextRunsQueuedEvents() {
        AtomicInteger published = new AtomicInteger();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
            context.register(AsyncConfig.class);
            context.refresh();
            ThreadPoolTaskExecutor kafkaPublisher =
                    context.getBean(AsyncConfig.KAFKA_PUBLISHER_EXECUTOR, ThreadPoolTaskExecutor.class);
            for (int i = 0; i < 50; i++) {
                kafkaPublisher.execute(() -> {
                    sleep(5);
                    published.incrementAndGet();
                });
            }
        }

        assertThat(published).hasValue(50);
    }

    private ThreadPoolTaskExecutor initialised(ThreadPoolTaskExecutor pool) {
        pool.initialize();
        pools.add(pool);
        return pool;
    }

    /** Occupies every thread and queue slot until {@link #release} opens. */
    private void fill(ThreadPoolTaskExecutor pool) {
        int capacity = pool.getMaxPoolSize() + pool.getQueueCapacity();
        for (int i = 0; i < capacity; i++) {
            pool.execute(() -> await(release));
        }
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

    private double rejected(String executor, String reason) {
        return meterRegistry.get(CountingRejectedExecutionHandler.METRIC)
                .tag("name", executor).tag("reason", reason).counter().count();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
