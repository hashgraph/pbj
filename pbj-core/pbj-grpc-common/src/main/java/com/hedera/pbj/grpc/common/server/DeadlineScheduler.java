// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

/** Schedules call deadlines. Implemented by each transport, for example on a timer thread or an event loop. */
public interface DeadlineScheduler {
    /**
     * Schedule a task to run once after a delay.
     *
     * @param delayNanos the delay in nanoseconds, zero or more
     * @param task the task to run, on a thread of the scheduler's choosing
     * @return a handle to cancel the task
     */
    Cancellable schedule(long delayNanos, Runnable task);

    /** A handle to a scheduled task. */
    interface Cancellable {
        /** Cancel the task if it has not run yet. Thread-safe and idempotent. */
        void cancel();
    }
}
