// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Tests how the per-call serial executor handles a delegate that rejects its drains. */
@Timeout(30)
class SerialExecutorTest {
    private final EventExecutor eventLoop = new DefaultEventExecutor();

    @AfterEach
    void tearDown() {
        eventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    /** Submit a task from the event loop, as the call's handler does, and wait until the submit returns. */
    private void executeOnEventLoop(final SerialExecutor serial, final Runnable task) {
        eventLoop.submit(() -> serial.execute(task)).syncUninterruptibly();
    }

    /** Count the drains the delegate rejects. */
    private static Executor countingRejections(final Executor delegate, final AtomicInteger rejections) {
        return task -> {
            try {
                delegate.execute(task);
            } catch (final RejectedExecutionException e) {
                rejections.incrementAndGet();
                throw e;
            }
        };
    }

    @Test
    void shutDownExecutorDropsTasksWithoutRetrying() throws Exception {
        final ExecutorService delegate = Executors.newSingleThreadExecutor();
        delegate.shutdown();
        final AtomicInteger rejections = new AtomicInteger();
        // The delegate itself, so the serial executor can see that it is shut down.
        final SerialExecutor serial = new SerialExecutor(delegate, eventLoop);
        final AtomicInteger ran = new AtomicInteger();

        executeOnEventLoop(serial, ran::incrementAndGet);
        executeOnEventLoop(serial, ran::incrementAndGet);
        Thread.sleep(100);
        assertThat(ran.get()).isZero();

        // The same through a wrapper that hides the shutdown: only the time bound stops the retries.
        final SerialExecutor wrapped = new SerialExecutor(
                countingRejections(delegate, rejections), eventLoop, TimeUnit.MILLISECONDS.toNanos(50));
        executeOnEventLoop(wrapped, ran::incrementAndGet);
        Thread.sleep(400);
        final int afterGiveUp = rejections.get();
        assertThat(afterGiveUp).isGreaterThan(1);
        Thread.sleep(200);
        assertThat(rejections.get()).isEqualTo(afterGiveUp);
        assertThat(ran.get()).isZero();
    }

    @Test
    void alwaysRejectingExecutorGivesUpAfterBound() throws Exception {
        final AtomicInteger rejections = new AtomicInteger();
        final SerialExecutor serial = new SerialExecutor(
                task -> {
                    rejections.incrementAndGet();
                    throw new RejectedExecutionException("always");
                },
                eventLoop,
                TimeUnit.MILLISECONDS.toNanos(100));
        final AtomicInteger ran = new AtomicInteger();

        executeOnEventLoop(serial, ran::incrementAndGet);
        // Retried every 1 ms for 100 ms, then dropped.
        Thread.sleep(500);
        final int afterGiveUp = rejections.get();
        assertThat(afterGiveUp).isGreaterThan(1);
        Thread.sleep(200);
        assertThat(rejections.get()).isEqualTo(afterGiveUp);
        assertThat(ran.get()).isZero();

        // Still rejecting: a later task is dropped at once rather than retried for another bound.
        executeOnEventLoop(serial, ran::incrementAndGet);
        Thread.sleep(100);
        assertThat(rejections.get()).isEqualTo(afterGiveUp + 1);
        assertThat(ran.get()).isZero();
    }

    @Test
    void briefRejectionIsRetriedInOrder() throws Exception {
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            final AtomicInteger rejectionsLeft = new AtomicInteger(5);
            final SerialExecutor serial = new SerialExecutor(
                    task -> {
                        if (rejectionsLeft.getAndDecrement() > 0) {
                            throw new RejectedExecutionException("busy");
                        }
                        pool.execute(task);
                    },
                    eventLoop);
            final List<Integer> ran = new CopyOnWriteArrayList<>();
            for (int i = 0; i < 3; i++) {
                final int n = i;
                executeOnEventLoop(serial, () -> ran.add(n));
            }
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (ran.size() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(ran).containsExactly(0, 1, 2);
        } finally {
            pool.shutdownNow();
        }
    }
}
