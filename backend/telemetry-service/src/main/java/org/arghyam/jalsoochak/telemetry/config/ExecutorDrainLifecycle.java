package org.arghyam.jalsoochak.telemetry.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Drains executors, in the given order, when the context stops. {@link #PHASE} runs it after the web
 * server has stopped taking requests and before Spring Kafka's producer factory closes its producer
 * (phase {@code Integer.MIN_VALUE}), so queued tasks still have the database and a producer that flushes
 * their events on close. The executors' own wait-on-shutdown would drain at bean destruction, after that
 * producer has closed.
 */
@Slf4j
public class ExecutorDrainLifecycle implements SmartLifecycle {

    static final int PHASE = 0;

    /** An executor and how long to wait for it to run its queued and running tasks. */
    public record Drain(String name, ThreadPoolTaskExecutor executor, Duration timeout) {
    }

    private final List<Drain> drains;
    private volatile boolean running;

    public ExecutorDrainLifecycle(List<Drain> drains) {
        this.drains = List.copyOf(drains);
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        drains.forEach(ExecutorDrainLifecycle::drain);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }

    private static void drain(Drain drain) {
        ThreadPoolExecutor pool = drain.executor().getThreadPoolExecutor();
        pool.shutdown();
        try {
            if (pool.awaitTermination(drain.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int abandoned = pool.shutdownNow().size();
        log.warn("{} did not drain within {}; {} queued tasks abandoned and running tasks interrupted",
                drain.name(), drain.timeout(), abandoned);
    }
}
