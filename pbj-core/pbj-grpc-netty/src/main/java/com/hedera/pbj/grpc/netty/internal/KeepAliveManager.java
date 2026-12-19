// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Server keepalive for one connection: once nothing has been read for the keepalive time, send a {@code PING}; if
 * nothing at all (the ack or any other frame) is read within the keepalive timeout, the connection is considered
 * dead. Used on the connection's event loop only.
 */
final class KeepAliveManager {
    /** Sends keepalive pings and closes the connection when one goes unanswered. */
    interface Pinger {
        /** Send a keepalive {@code PING}. */
        void ping();

        /** Nothing was read within the keepalive timeout after a ping: close the connection. */
        void onPingTimeout();
    }

    private enum State {
        /** Waiting for the connection to be quiet for the keepalive time. */
        PING_SCHEDULED,
        /** A ping was sent; waiting for anything to be read. */
        PING_SENT,
        /** Stopped, or the ping timed out. */
        STOPPED
    }

    private final EventExecutor eventLoop;
    private final Pinger pinger;
    private final long keepAliveTimeNanos;
    private final long keepAliveTimeoutNanos;
    private final Runnable pingTask = this::onPingDue;
    private final Runnable timeoutTask = this::onTimeout;

    private State state = State.STOPPED;
    private long lastReadNanos;
    private ScheduledFuture<?> pingFuture;
    private ScheduledFuture<?> timeoutFuture;

    /**
     * Create a keepalive manager. Call {@link #start()} to begin.
     *
     * @param eventLoop the connection's event loop
     * @param pinger sends pings and closes the connection
     * @param keepAliveTimeNanos how long the connection may be quiet before a ping
     * @param keepAliveTimeoutNanos how long to wait for anything to be read after a ping
     */
    KeepAliveManager(
            @NonNull final EventExecutor eventLoop,
            @NonNull final Pinger pinger,
            final long keepAliveTimeNanos,
            final long keepAliveTimeoutNanos) {
        this.eventLoop = requireNonNull(eventLoop);
        this.pinger = requireNonNull(pinger);
        this.keepAliveTimeNanos = keepAliveTimeNanos;
        this.keepAliveTimeoutNanos = keepAliveTimeoutNanos;
    }

    /** Start watching the connection. */
    void start() {
        lastReadNanos = System.nanoTime();
        state = State.PING_SCHEDULED;
        pingFuture = eventLoop.schedule(pingTask, keepAliveTimeNanos, TimeUnit.NANOSECONDS);
    }

    /** Something was read from the client. */
    void onDataReceived() {
        if (state == State.PING_SCHEDULED) {
            lastReadNanos = System.nanoTime();
        } else if (state == State.PING_SENT) {
            // The client is alive: stop waiting, and ping again after the next quiet period.
            timeoutFuture.cancel(false);
            start();
        }
    }

    /** Stop: cancel any scheduled ping or timeout. */
    void stop() {
        state = State.STOPPED;
        if (pingFuture != null) {
            pingFuture.cancel(false);
        }
        if (timeoutFuture != null) {
            timeoutFuture.cancel(false);
        }
    }

    private void onPingDue() {
        if (state != State.PING_SCHEDULED) {
            return;
        }
        final long quietUntilPing = lastReadNanos + keepAliveTimeNanos - System.nanoTime();
        if (quietUntilPing > 0) {
            // Read since the ping was scheduled: wait for the rest of the quiet period.
            pingFuture = eventLoop.schedule(pingTask, quietUntilPing, TimeUnit.NANOSECONDS);
            return;
        }
        state = State.PING_SENT;
        timeoutFuture = eventLoop.schedule(timeoutTask, keepAliveTimeoutNanos, TimeUnit.NANOSECONDS);
        pinger.ping();
    }

    private void onTimeout() {
        if (state != State.PING_SENT) {
            return;
        }
        state = State.STOPPED;
        pinger.onPingTimeout();
    }
}
