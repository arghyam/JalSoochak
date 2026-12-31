package org.arghyam.jalsoochak.analytics.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class AggregationRefreshQueueTest {

    private static final int WAIT_MS = 5000;
    private static final LocalDate JAN_1 = LocalDate.of(2026, 1, 1);
    /** Later than every other date here, so it runs last. */
    private static final LocalDate LAST = LocalDate.of(2026, 12, 31);

    private final AggregationService aggregation = mock(AggregationService.class);
    private final AggregationRefreshQueue queue = new AggregationRefreshQueue(aggregation);
    private final CountDownLatch release = new CountDownLatch(1);
    private final Logger logger = (Logger) LoggerFactory.getLogger(AggregationRefreshQueue.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        queue.stop();
        logger.detachAppender(logs);
    }

    @Test
    void reaggregatesALongRangeInChunks() {
        queue.refresh(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 8, 15), "test");
        awaitTheRest();

        InOrder order = inOrder(aggregation);
        order.verify(aggregation).backfillWindow(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));
        order.verify(aggregation).backfillWindow(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 15));
        order.verify(aggregation).backfillWindow(LAST, LAST);
        verifyNoMoreInteractions(aggregation);
    }

    @Test
    void mergesOverlappingRangesAndLeavesGapsAlone() {
        holdTheWorkerOn(JAN_1);

        queue.refresh(LocalDate.of(2026, 7, 5), LocalDate.of(2026, 7, 10), "a");
        queue.refresh(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 6), "b");
        queue.refresh(LocalDate.of(2026, 7, 11), LocalDate.of(2026, 7, 12), "c");
        queue.refresh(LocalDate.of(2026, 7, 5), LocalDate.of(2026, 7, 10), "d");
        queue.refresh(LocalDate.of(2026, 7, 20), LocalDate.of(2026, 7, 21), "e");
        release.countDown();
        awaitTheRest();

        InOrder order = inOrder(aggregation);
        order.verify(aggregation).backfillWindow(JAN_1, JAN_1);
        order.verify(aggregation).backfillWindow(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 12));
        order.verify(aggregation).backfillWindow(LocalDate.of(2026, 7, 20), LocalDate.of(2026, 7, 21));
        order.verify(aggregation).backfillWindow(LAST, LAST);
        verifyNoMoreInteractions(aggregation);
    }

    @Test
    void aDateQueuedAgainWhileItRunsIsRunAgain() {
        holdTheWorkerOn(JAN_1);

        queue.refresh(JAN_1, JAN_1, "facts changed since the run began");
        release.countDown();
        awaitTheRest();

        verify(aggregation, times(2)).backfillWindow(JAN_1, JAN_1);
    }

    @Test
    void aFailedChunkIsLoggedWithItsCauseAndTheLaterOnesStillRun() {
        doThrow(new IllegalStateException("db down"))
                .when(aggregation).backfillWindow(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));

        queue.refresh(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 8, 15), "test");
        awaitTheRest();

        verify(aggregation).backfillWindow(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 15));
        assertThat(warnings()).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains("2026-07-01..2026-07-31");
            assertThat(event.getThrowableProxy().getMessage()).isEqualTo("db down");
        });
    }

    @Test
    void shutdownNamesTheRunningAndPendingDatesAndDropsThePendingOnes() throws InterruptedException {
        holdTheWorkerOn(JAN_1);
        queue.refresh(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 8, 15), "test");
        queue.refresh(LocalDate.of(2026, 9, 3), LocalDate.of(2026, 9, 4), "test");

        queue.stop();

        assertThat(warnings()).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .contains("2026-01-01..2026-01-01", "2026-07-01..2026-08-15", "2026-09-03..2026-09-04"));
        release.countDown();
        assertThat(queue.executor.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS)).isTrue();
        verify(aggregation).backfillWindow(JAN_1, JAN_1);
        verifyNoMoreInteractions(aggregation);
    }

    @Test
    void anIdleShutdownLogsNothing() {
        queue.refresh(JAN_1, JAN_1, "test");
        verify(aggregation, timeout(WAIT_MS)).backfillWindow(JAN_1, JAN_1);
        await().until(() -> queue.executor.getActiveCount() == 0);

        queue.stop();

        assertThat(warnings()).isEmpty();
    }

    @Test
    void aRangeQueuedAfterShutdownIsNamedToo() {
        queue.stop();

        queue.refresh(LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 2), "test");

        assertThat(warnings()).singleElement().satisfies(event ->
                assertThat(event.getFormattedMessage()).contains("2026-07-01..2026-07-02"));
        verifyNoMoreInteractions(aggregation);
    }

    /** Keeps the worker busy on {@code day} until {@link #release} opens. */
    private void holdTheWorkerOn(LocalDate day) {
        doAnswer(invocation -> release.await(WAIT_MS, TimeUnit.MILLISECONDS))
                .when(aggregation).backfillWindow(day, day);
        queue.refresh(day, day, "hold");
        verify(aggregation, timeout(WAIT_MS)).backfillWindow(day, day);
    }

    /** Returns once everything queued before it has run. */
    private void awaitTheRest() {
        queue.refresh(LAST, LAST, "last");
        verify(aggregation, timeout(WAIT_MS)).backfillWindow(LAST, LAST);
    }

    private List<ILoggingEvent> warnings() {
        return logs.list.stream().filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN)).toList();
    }
}
