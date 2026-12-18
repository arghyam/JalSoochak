package org.arghyam.jalsoochak.user.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Drains an executor when the context stops. {@link #PHASE} runs it after the web server has stopped
 * taking requests and before Spring Kafka's producer factory closes its producer (phase
 * {@code Integer.MIN_VALUE}), so queued tasks still have the database and a producer that flushes their
 * events on close. The executor's own wait-on-shutdown would drain at bean destruction, after that
 * producer has closed.
 */
@Slf4j
public class ExecutorDrainLifecycle implements SmartLifecycle {

    static final int PHASE = 0;

    private final String name;
    private final ThreadPoolTaskExecutor executor;
    private final Duration timeout;
    private volatile boolean running;

    public ExecutorDrainLifecycle(String name, ThreadPoolTaskExecutor executor, Duration timeout) {
        this.name = name;
        this.executor = executor;
        this.timeout = timeout;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        running = false;
        ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
        pool.shutdown();
        try {
            if (pool.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int abandoned = pool.shutdownNow().size();
        log.warn("{} did not drain within {}; {} queued tasks abandoned and running tasks interrupted",
                name, timeout, abandoned);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
