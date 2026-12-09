// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Client keepalive for one connection: once nothing has been read for the keepalive interval while calls are open,
 * send a {@code PING}; if nothing at all (the ack or any other frame) is read within the keepalive timeout, the
 * connection is dead. A connection with no open calls is not pinged, as servers by default only allow pings during
 * calls. Used on the connection's event loop only.
 *
 * <p>Adapted from the Netty server's keepalive manager, so the client does not depend on the server module.
 */
final class KeepAliveManager {
    /** Sends keepalive pings and closes the connection when one goes unanswered. */
    interface Pinger {
        /** Whether the connection has open calls, so a ping is worth sending. */
        boolean hasOpenCalls();

        /** Send a keepalive {@code PING}. */
        void ping();

        /** Nothing was read within the keepalive timeout after a ping: close the connection. */
        void onPingTimeout();
    }

    private enum State {
        /** Waiting for the connection to be quiet for the keepalive interval. */
        PING_SCHEDULED,
        /** A ping was sent; waiting for anything to be read. */
        PING_SENT,
        /** Stopped, or the ping timed out. */
        STOPPED
    }

    private final EventExecutor eventLoop;
    private final Pinger pinger;
    private final long intervalNanos;
    private final long timeoutNanos;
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
     * @param intervalNanos how long the connection may be quiet before a ping
     * @param timeoutNanos how long to wait for anything to be read after a ping
     */
    KeepAliveManager(
            @NonNull final EventExecutor eventLoop,
            @NonNull final Pinger pinger,
            final long intervalNanos,
            final long timeoutNanos) {
        this.eventLoop = requireNonNull(eventLoop);
        this.pinger = requireNonNull(pinger);
        this.intervalNanos = intervalNanos;
        this.timeoutNanos = timeoutNanos;
    }

    /** Start watching the connection. */
    void start() {
        lastReadNanos = System.nanoTime();
        state = State.PING_SCHEDULED;
        pingFuture = eventLoop.schedule(pingTask, intervalNanos, TimeUnit.NANOSECONDS);
    }

    /** Something was read from the server. */
    void onDataReceived() {
        if (state == State.PING_SCHEDULED) {
            lastReadNanos = System.nanoTime();
        } else if (state == State.PING_SENT) {
            // The server is alive: stop waiting, and ping again after the next quiet period.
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
        final long quietUntilPing = lastReadNanos + intervalNanos - System.nanoTime();
        if (quietUntilPing > 0) {
            // Read since the ping was scheduled: wait for the rest of the quiet period.
            pingFuture = eventLoop.schedule(pingTask, quietUntilPing, TimeUnit.NANOSECONDS);
            return;
        }
        if (!pinger.hasOpenCalls()) {
            // Nothing to keep alive: check again after another quiet period.
            start();
            return;
        }
        state = State.PING_SENT;
        timeoutFuture = eventLoop.schedule(timeoutTask, timeoutNanos, TimeUnit.NANOSECONDS);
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
