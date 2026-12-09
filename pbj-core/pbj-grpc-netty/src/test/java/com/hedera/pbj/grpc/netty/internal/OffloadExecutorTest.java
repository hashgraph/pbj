// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Tests the server's own callback pool. */
class OffloadExecutorTest {
    @Test
    void runsOnNamedDaemonThreads() throws Exception {
        final OffloadExecutor pool = new OffloadExecutor(4, () -> {});
        try {
            final CompletableFuture<Thread> thread = new CompletableFuture<>();
            pool.execute(() -> thread.complete(Thread.currentThread()));
            final Thread ran = thread.get(5, TimeUnit.SECONDS);
            assertThat(ran.getName()).matches("pbj-grpc-\\d+");
            assertThat(ran.isDaemon()).isTrue();
        } finally {
            pool.shutdown(Duration.ofSeconds(1));
        }
    }

    @Test
    void growsPerBlockedTaskThenQueuesPastCap() throws Exception {
        final AtomicInteger saturated = new AtomicInteger();
        final OffloadExecutor pool = new OffloadExecutor(2, saturated::incrementAndGet);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch blockedStarted = new CountDownLatch(2);
        final CountDownLatch queuedRan = new CountDownLatch(1);
        try {
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> {
                    blockedStarted.countDown();
                    await(release);
                });
            }
            // Two blocked tasks get a thread each rather than queuing behind one another.
            assertThat(blockedStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pool.threadCount()).isEqualTo(2);
            // The third task is past the cap: it queues instead of being rejected.
            pool.execute(queuedRan::countDown);
            assertThat(saturated.get()).isEqualTo(1);
            assertThat(queuedRan.await(200, TimeUnit.MILLISECONDS)).isFalse();
            release.countDown();
            assertThat(queuedRan.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pool.threadCount()).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdown(Duration.ofSeconds(1));
        }
    }

    @Test
    void reusesIdleThread() throws Exception {
        final OffloadExecutor pool = new OffloadExecutor(8, () -> {});
        try {
            for (int i = 0; i < 20; i++) {
                final CountDownLatch done = new CountDownLatch(1);
                pool.execute(done::countDown);
                assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
                // Let the thread return to waiting for work.
                Thread.sleep(5);
            }
            assertThat(pool.threadCount()).isLessThanOrEqualTo(2);
        } finally {
            pool.shutdown(Duration.ofSeconds(1));
        }
    }

    @Test
    void rejectsAfterShutdown() {
        final OffloadExecutor pool = new OffloadExecutor(1, () -> {});
        pool.shutdown(Duration.ZERO);
        assertThatThrownBy(() -> pool.execute(() -> {})).isInstanceOf(RejectedExecutionException.class);
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Threads that retire while a task is being queued past the cap must not strand it. A tiny keep-alive makes the
     * only thread retire constantly, racing every queued task.
     */
    @Test
    void queuedTaskRunsWhenThreadsRetire() throws Exception {
        final OffloadExecutor pool = new OffloadExecutor(1, TimeUnit.MICROSECONDS.toNanos(1), () -> {});
        try {
            for (int i = 0; i < 20_000; i++) {
                final CountDownLatch done = new CountDownLatch(2);
                pool.execute(done::countDown);
                pool.execute(done::countDown);
                assertThat(done.await(5, TimeUnit.SECONDS))
                        .as("iteration %d", i)
                        .isTrue();
            }
        } finally {
            pool.shutdown(Duration.ofSeconds(1));
        }
    }
}
