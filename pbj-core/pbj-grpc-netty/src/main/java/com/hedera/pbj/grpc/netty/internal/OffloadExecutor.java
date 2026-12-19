// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The server's own pool for application callbacks: cached platform daemon threads named {@code pbj-grpc-<n>}. A task
 * goes to an idle thread if there is one, otherwise to a new thread, up to {@code maxThreads}. Past that, tasks queue
 * without bound until a thread is free. Threads idle for 60 seconds retire.
 */
public final class OffloadExecutor implements Executor {
    /** How long an idle thread waits for work before it retires. */
    private static final long KEEP_ALIVE_SECONDS = 60;

    /** Submitted only to start a thread, which then takes queued tasks. */
    private static final Runnable NO_OP = () -> {};

    private final ThreadPoolExecutor pool;

    /**
     * Create a pool.
     *
     * @param maxThreads the most threads
     * @param onSaturated called, on the submitting thread, each time a task is queued because every thread is busy
     */
    public OffloadExecutor(final int maxThreads, @NonNull final Runnable onSaturated) {
        this(maxThreads, TimeUnit.SECONDS.toNanos(KEEP_ALIVE_SECONDS), onSaturated);
    }

    /**
     * Create a pool with a given idle time before threads retire.
     *
     * @param maxThreads the most threads
     * @param keepAliveNanos how long an idle thread waits for work before it retires
     * @param onSaturated called, on the submitting thread, each time a task is queued because every thread is busy
     */
    OffloadExecutor(final int maxThreads, final long keepAliveNanos, @NonNull final Runnable onSaturated) {
        if (maxThreads <= 0) {
            throw new IllegalArgumentException("maxThreads must be positive");
        }
        requireNonNull(onSaturated, "onSaturated");
        final HandOffQueue queue = new HandOffQueue();
        this.pool = new ThreadPoolExecutor(
                0, maxThreads, keepAliveNanos, TimeUnit.NANOSECONDS, queue, new NamedDaemonThreads(), (task, pool) -> {
                    if (pool.isShutdown()) {
                        throw new RejectedExecutionException("pbj-grpc offload pool is shut down");
                    }
                    onSaturated.run();
                    queue.enqueue(task);
                    // Every thread may have retired between the rejection and the enqueue, which would strand the
                    // task. Start a thread to pick it up.
                    if (pool.getPoolSize() == 0) {
                        pool.execute(NO_OP);
                    }
                });
    }

    @Override
    public void execute(@NonNull final Runnable task) {
        pool.execute(task);
    }

    /**
     * Get the number of threads in the pool.
     *
     * @return the current thread count
     */
    public int threadCount() {
        return pool.getPoolSize();
    }

    /**
     * Stop accepting tasks and wait up to {@code timeout} for queued and running tasks to finish, then interrupt any
     * still running.
     *
     * @param timeout the longest time to wait
     */
    public void shutdown(@NonNull final Duration timeout) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(Math.max(0, timeout.toNanos()), TimeUnit.NANOSECONDS)) {
                pool.shutdownNow();
            }
        } catch (final InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A queue that only accepts a task from {@link ThreadPoolExecutor#execute} if an idle thread is waiting to take
     * it, so the pool starts a new thread instead of queuing. Tasks rejected at the thread limit are queued with
     * {@link #enqueue}, where any thread that becomes idle picks them up.
     */
    private static final class HandOffQueue extends LinkedTransferQueue<Runnable> {
        @Override
        public boolean offer(final Runnable task) {
            return tryTransfer(task);
        }

        void enqueue(final Runnable task) {
            super.offer(task);
        }
    }

    /** Creates daemon threads named {@code pbj-grpc-<n>}. */
    private static final class NamedDaemonThreads implements ThreadFactory {
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public Thread newThread(@NonNull final Runnable task) {
            final Thread thread = new Thread(task, "pbj-grpc-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
