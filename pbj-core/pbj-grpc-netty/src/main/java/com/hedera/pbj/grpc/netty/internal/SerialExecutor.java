// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.util.concurrent.EventExecutor;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the tasks of one stream on a delegate executor one at a time, in submission order. Lock-free: tasks go on a
 * multi-producer queue and at most one drain task is submitted to the delegate at a time.
 *
 * <p>If the delegate rejects the drain task, saturation is reported and the drain is retried: on the submitting thread
 * if that is not the event loop, otherwise on the event loop after 1 ms, so the event loop never runs application
 * code that might block.
 */
final class SerialExecutor implements Executor, Runnable {
    private static final System.Logger LOGGER = System.getLogger(SerialExecutor.class.getName());

    /** How long to wait before retrying a rejected drain from the event loop. */
    private static final long RETRY_MILLIS = 1;

    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Executor delegate;
    private final EventExecutor eventLoop;
    private final Runnable onSaturated;

    /**
     * Create a serial executor.
     *
     * @param delegate the executor that runs the tasks
     * @param eventLoop the stream's event loop, where rejected drains are retried
     * @param onSaturated called when the delegate rejects a drain
     */
    SerialExecutor(
            @NonNull final Executor delegate,
            @NonNull final EventExecutor eventLoop,
            @NonNull final Runnable onSaturated) {
        this.delegate = requireNonNull(delegate);
        this.eventLoop = requireNonNull(eventLoop);
        this.onSaturated = requireNonNull(onSaturated);
    }

    @Override
    public void execute(@NonNull final Runnable task) {
        tasks.add(requireNonNull(task));
        if (scheduled.compareAndSet(false, true)) {
            submit();
        }
    }

    /** Submit the drain to the delegate. Called only by the thread that set {@link #scheduled}. */
    private void submit() {
        try {
            delegate.execute(this);
        } catch (final RejectedExecutionException e) {
            onSaturated.run();
            if (eventLoop.inEventLoop()) {
                if (eventLoop.isShuttingDown()) {
                    LOGGER.log(
                            WARNING, "Dropping gRPC callbacks: executor rejected them and the event loop is closing");
                    tasks.clear();
                    scheduled.set(false);
                } else {
                    eventLoop.schedule(this::submit, RETRY_MILLIS, TimeUnit.MILLISECONDS);
                }
            } else {
                // Run on the submitting thread, which is allowed to block.
                run();
            }
        }
    }

    /** Drain the queue. Runs on the delegate, one drain at a time. */
    @Override
    public void run() {
        try {
            Runnable task;
            while ((task = tasks.poll()) != null) {
                try {
                    task.run();
                } catch (final RuntimeException e) {
                    LOGGER.log(WARNING, "gRPC callback failed", e);
                }
            }
        } finally {
            scheduled.set(false);
            // A task added after the last poll, but before the flag was cleared, must still run.
            if (!tasks.isEmpty() && scheduled.compareAndSet(false, true)) {
                submit();
            }
        }
    }
}
