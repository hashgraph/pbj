// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.util.concurrent.EventExecutor;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the reply callbacks of one call on a delegate executor one at a time, in submission order. Lock-free: tasks go
 * on a multi-producer queue and at most one drain task is submitted to the delegate at a time.
 *
 * <p>If the delegate rejects the drain task, the drain is retried: on the submitting thread if that is not a Netty
 * event loop, otherwise on the call's event loop every 1 ms, so no event loop runs application code that might block.
 * Retrying stops, and the queued tasks are dropped, once the event loop is closing, the delegate is shut down (the
 * client's own pool, shut down by closing the client after every call was ended, or a shut-down
 * {@link ExecutorService}), or the delegate has rejected every retry for {@link #MAX_REJECTING_NANOS}. A drop from the
 * client's own pool is logged at debug level; otherwise the first drop in the process is logged as a warning, later
 * ones at debug level.
 *
 * <p>A copy of the Netty server's serial executor, so the client does not depend on the server module.
 */
public final class SerialExecutor implements Executor, Runnable {
    private static final System.Logger LOGGER = System.getLogger(SerialExecutor.class.getName());

    /** How long to wait before retrying a rejected drain from the event loop. */
    private static final long RETRY_MILLIS = 1;

    /** How long a delegate may keep rejecting drains retried on the event loop before the tasks are dropped. */
    static final long MAX_REJECTING_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Set once a drop has been logged as a warning, so a dead executor does not flood the log. */
    private static final AtomicBoolean DROP_WARNED = new AtomicBoolean();

    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final Executor delegate;
    private final EventExecutor eventLoop;
    private final long maxRejectingNanos;

    /**
     * When the delegate began rejecting retried drains, valid while {@link #rejecting} is set. Both are used only by
     * the thread that set {@link #scheduled}, and handed over with it.
     */
    private long rejectingSinceNanos;

    private boolean rejecting;

    /**
     * Create a serial executor.
     *
     * @param delegate the executor that runs the tasks
     * @param eventLoop the call's event loop, where rejected drains are retried
     */
    public SerialExecutor(@NonNull final Executor delegate, @NonNull final EventExecutor eventLoop) {
        this(delegate, eventLoop, MAX_REJECTING_NANOS);
    }

    /**
     * Create a serial executor with a given bound on retrying rejected drains.
     *
     * @param delegate the executor that runs the tasks
     * @param eventLoop the call's event loop, where rejected drains are retried
     * @param maxRejectingNanos how long the delegate may keep rejecting retried drains before the tasks are dropped
     */
    SerialExecutor(
            @NonNull final Executor delegate, @NonNull final EventExecutor eventLoop, final long maxRejectingNanos) {
        this.delegate = requireNonNull(delegate);
        this.eventLoop = requireNonNull(eventLoop);
        this.maxRejectingNanos = maxRejectingNanos;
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
            if (!NettyThreads.isEventLoop()) {
                // Run on the submitting thread, which is allowed to block.
                run();
                return;
            }
            final long now = System.nanoTime();
            if (!rejecting) {
                rejecting = true;
                rejectingSinceNanos = now;
            }
            if (delegate instanceof final OffloadExecutor pool && (pool.isShutdown() || eventLoop.isShuttingDown())) {
                // Expected: the client is closing, and every call was ended first.
                LOGGER.log(DEBUG, "Dropping gRPC reply callbacks: the client is closed");
                dropQueued();
            } else if (eventLoop.isShuttingDown()) {
                drop("the client is closing");
            } else if (delegate instanceof final ExecutorService service && service.isShutdown()) {
                drop("the executor is shut down");
            } else if (now - rejectingSinceNanos >= maxRejectingNanos) {
                drop("the executor kept rejecting them");
            } else {
                eventLoop.schedule(this::submit, RETRY_MILLIS, TimeUnit.MILLISECONDS);
            }
        }
    }

    /** Drop every queued task and stop retrying, logging a warning the first time in the process. */
    private void drop(@NonNull final String reason) {
        final System.Logger.Level level = DROP_WARNED.compareAndSet(false, true) ? WARNING : DEBUG;
        LOGGER.log(level, "Dropping gRPC reply callbacks: the executor rejected them and " + reason);
        dropQueued();
    }

    /**
     * Drop every queued task and stop retrying. Tasks added later are offered to the delegate again, but are dropped
     * at once if it still rejects them, until a drain runs.
     */
    private void dropQueued() {
        tasks.clear();
        scheduled.set(false);
        // A task added after the clear, but before the flag was cleared, must still be tried.
        if (!tasks.isEmpty() && scheduled.compareAndSet(false, true)) {
            submit();
        }
    }

    /** Drain the queue. Runs on the delegate, one drain at a time. */
    @Override
    public void run() {
        rejecting = false;
        try {
            Runnable task;
            while ((task = tasks.poll()) != null) {
                try {
                    task.run();
                } catch (final RuntimeException e) {
                    LOGGER.log(WARNING, "gRPC reply callback failed", e);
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
