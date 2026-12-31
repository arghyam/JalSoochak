package org.arghyam.jalsoochak.analytics.service;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Re-aggregates past dates in the background, for a change that rewrote facts on dates the nightly
 * lookback ({@code analytics.aggregation.daily.lookback-days}) will not reach again.
 *
 * <p>Off the Kafka consumer thread on purpose: a window of several weeks can outlast the consumer's
 * poll interval. Waiting dates are kept as a set, so overlapping requests cost one run. Each chunk is a
 * {@link AggregationService#backfillWindow} call, which waits for the aggregation lock rather than
 * skipping. Dates that fail, or are unfinished at shutdown, are named in a WARN and not retried:
 * {@code ANALYTICS_AGG_BACKFILL_*} re-runs them.
 */
@Component
@Slf4j
public class AggregationRefreshQueue {

    static final int CHUNK_DAYS = 31;

    private record Chunk(LocalDate from, LocalDate to) {
        @Override
        public String toString() {
            return from + ".." + to;
        }
    }

    private final AggregationService aggregationService;

    // Both guarded by this object's lock.
    private final NavigableSet<LocalDate> pending = new TreeSet<>();
    private Chunk running;

    /** Holds one waiting run at most: that run takes every pending date, so another can be discarded. */
    final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(1), r -> {
        Thread t = new Thread(r, "aggregation-refresh");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.DiscardPolicy());

    public AggregationRefreshQueue(AggregationService aggregationService) {
        this.aggregationService = aggregationService;
    }

    /** Queues {@code from..to} (both included). Runs oldest first, in chunks of up to {@value #CHUNK_DAYS} days. */
    public void refresh(LocalDate from, LocalDate to, String reason) {
        synchronized (this) {
            for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
                pending.add(date);
            }
        }
        log.info("[aggregation-refresh] queued {}..{} ({})", from, to, reason);
        executor.execute(this::runPending);
        if (executor.isShutdown()) {
            dropUnfinished();
        }
    }

    private void runPending() {
        for (Chunk chunk = startNext(); chunk != null; chunk = startNext()) {
            try {
                aggregationService.backfillWindow(chunk.from(), chunk.to());
                log.info("[aggregation-refresh] re-aggregated {}", chunk);
            } catch (RuntimeException e) {
                log.warn("[aggregation-refresh] failed for {}; re-run it with the aggregation backfill", chunk, e);
            }
        }
    }

    /** Leaves {@code pending} before it runs, so a date whose facts change meanwhile is queued again. */
    private synchronized Chunk startNext() {
        running = pollPending(CHUNK_DAYS);
        return running;
    }

    /** Removes the oldest consecutive pending dates, up to {@code maxDays} of them; null when none are left. */
    private Chunk pollPending(int maxDays) {
        LocalDate from = pending.pollFirst();
        if (from == null) {
            return null;
        }
        LocalDate to = from;
        for (int days = 1; days < maxDays && pending.remove(to.plusDays(1)); days++) {
            to = to.plusDays(1);
        }
        return new Chunk(from, to);
    }

    @PreDestroy
    void stop() {
        executor.shutdown();
        dropUnfinished();
    }

    private synchronized void dropUnfinished() {
        List<Chunk> unfinished = new ArrayList<>();
        if (running != null) {
            unfinished.add(running);
        }
        for (Chunk chunk = pollPending(Integer.MAX_VALUE); chunk != null; chunk = pollPending(Integer.MAX_VALUE)) {
            unfinished.add(chunk);
        }
        if (!unfinished.isEmpty()) {
            log.warn("[aggregation-refresh] shut down before finishing {}; re-run them with the aggregation backfill",
                    unfinished);
        }
    }
}
