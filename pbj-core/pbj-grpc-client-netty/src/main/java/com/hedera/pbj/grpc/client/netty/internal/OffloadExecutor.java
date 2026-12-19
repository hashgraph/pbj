// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A client's own pool for reply callbacks: cached platform daemon threads named {@code pbj-grpc-client-<n>}. A task
 * goes to an idle thread if there is one, otherwise to a new thread, up to {@code maxThreads}. Past that, tasks queue
 * without bound until a thread is free. Threads idle for 60 seconds retire.
 *
 * <p>A copy of the Netty server's pool, so the client does not depend on the server module.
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
     */
    public OffloadExecutor(final int maxThreads) {
        if (maxThreads <= 0) {
            throw new IllegalArgumentException("maxThreads must be positive");
        }
        final HandOffQueue queue = new HandOffQueue();
        this.pool = new ThreadPoolExecutor(
                0, maxThreads, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, queue, new NamedDaemonThreads(), (task, pool) -> {
                    if (pool.isShutdown()) {
                        throw new RejectedExecutionException("pbj-grpc-client offload pool is shut down");
                    }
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

    /** Stop accepting tasks. Tasks already queued still run; threads end once the queue is empty. Does not wait. */
    public void shutdown() {
        pool.shutdown();
    }

    /**
     * Check whether {@link #shutdown()} was called.
     *
     * @return true once shut down
     */
    public boolean isShutdown() {
        return pool.isShutdown();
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

    /** Creates daemon threads named {@code pbj-grpc-client-<n>}. */
    private static final class NamedDaemonThreads implements ThreadFactory {
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public Thread newThread(@NonNull final Runnable task) {
            final Thread thread = new Thread(task, "pbj-grpc-client-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
