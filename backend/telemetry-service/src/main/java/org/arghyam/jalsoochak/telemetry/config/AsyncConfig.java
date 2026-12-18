package org.arghyam.jalsoochak.telemetry.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration
@EnableAsync
public class AsyncConfig {

    static final String WHATSAPP_SYNC_EXECUTOR = "whatsAppSyncExecutor";
    static final String KAFKA_PUBLISHER_EXECUTOR = "kafkaPublisherExecutor";
    /** With the 15s web drain these fit Kubernetes' default 30s grace period: docs/deployment-sizing.md. */
    static final Duration WHATSAPP_SYNC_DRAIN_TIMEOUT = Duration.ofSeconds(8);
    static final Duration KAFKA_PUBLISHER_DRAIN_TIMEOUT = Duration.ofSeconds(5);

    /** A full queue rejects the image, so the webhook answers an error and the flow takes its error branch. */
    @Bean(name = WHATSAPP_SYNC_EXECUTOR)
    public ThreadPoolTaskExecutor whatsAppSyncExecutor(MeterRegistry meterRegistry) {
        RejectedExecutionHandler abort = new ThreadPoolExecutor.AbortPolicy();
        return executor("whatsapp-sync-", 200, new CountingRejectedExecutionHandler(
                WHATSAPP_SYNC_EXECUTOR, abort, abort, meterRegistry));
    }

    /**
     * A full queue publishes on the caller's thread, bounded by the producer's max.block.ms, rather than drop
     * the event. Once drained, the executor drops it.
     */
    @Bean(name = KAFKA_PUBLISHER_EXECUTOR)
    public ThreadPoolTaskExecutor kafkaPublisherExecutor(MeterRegistry meterRegistry) {
        return executor("kafka-pub-", 500, new CountingRejectedExecutionHandler(KAFKA_PUBLISHER_EXECUTOR,
                CountingRejectedExecutionHandler.RUN_ON_CALLER, new ThreadPoolExecutor.DiscardPolicy(),
                meterRegistry));
    }

    /** WhatsApp sync drains first: its tasks publish their events through the Kafka executor. */
    @Bean
    public ExecutorDrainLifecycle asyncExecutorDrain(
            @Qualifier(WHATSAPP_SYNC_EXECUTOR) ThreadPoolTaskExecutor whatsAppSyncExecutor,
            @Qualifier(KAFKA_PUBLISHER_EXECUTOR) ThreadPoolTaskExecutor kafkaPublisherExecutor) {
        return new ExecutorDrainLifecycle(List.of(
                new ExecutorDrainLifecycle.Drain(
                        WHATSAPP_SYNC_EXECUTOR, whatsAppSyncExecutor, WHATSAPP_SYNC_DRAIN_TIMEOUT),
                new ExecutorDrainLifecycle.Drain(
                        KAFKA_PUBLISHER_EXECUTOR, kafkaPublisherExecutor, KAFKA_PUBLISHER_DRAIN_TIMEOUT)));
    }

    private static ThreadPoolTaskExecutor executor(String threadNamePrefix, int queueCapacity,
                                                   RejectedExecutionHandler rejectionHandler) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setRejectedExecutionHandler(rejectionHandler);
        // Keep taking tasks while in-flight requests finish; asyncExecutorDrain then drains the queue.
        executor.setAcceptTasksAfterContextClose(true);
        // Stopping an executor first stops the drain that depends on it, so the default phase
        // (Integer.MAX_VALUE) would drain before the web drain.
        executor.setPhase(ExecutorDrainLifecycle.PHASE);
        return executor;
    }
}
