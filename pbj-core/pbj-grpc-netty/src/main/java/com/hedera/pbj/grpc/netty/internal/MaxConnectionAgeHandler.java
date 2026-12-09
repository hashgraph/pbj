// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Connection age and idle limits for one connection, driven by its {@link GrpcHttp2Handler}. When the connection is
 * older than the maximum age (with &plusmn;10% jitter, so connections made together do not all close together), or has
 * had no open streams for the maximum idle time, it is drained as grpc-java does:
 * <ol>
 *   <li>{@code GOAWAY(NO_ERROR)} with the largest stream id, so the client starts no new calls but streams already in
 *       flight are still accepted, and a {@code PING};
 *   <li>once the {@code PING} is acked (or after {@link #DRAIN_PING_TIMEOUT_NANOS}), {@code GOAWAY(NO_ERROR)} with the
 *       real last stream id, then a graceful close: open streams finish, and the connection is closed when the last
 *       one does, or forced closed after the grace period ({@code maxConnectionAgeGrace}, which also applies to
 *       idle drains, in case a stream opened while the drain began).
 * </ol>
 * Once {@link #stop() stopped}, when the connection closes, nothing more is scheduled. Used on the connection's event
 * loop only.
 */
final class MaxConnectionAgeHandler {
    /** What the limits need from the connection. Called on the event loop. */
    interface Connection {
        /** The number of open streams. */
        int openStreams();

        /** The id of the last stream the client opened. */
        int lastStreamCreated();

        /** Whether the connection is open and no {@code GOAWAY} has been sent, so a drain may start. */
        boolean isOpenForDrain();

        /** Send and flush {@code GOAWAY(NO_ERROR)}. */
        void sendGoAway(int lastStreamId, @NonNull String debugData);

        /** Send and flush a {@code PING}. */
        void sendPing(long data);

        /** Close gracefully once open streams finish, forcing it after {@code graceMillis} (-1 for no limit). */
        void closeGracefully(long graceMillis);
    }

    /** The payload of the drain {@code PING}, told apart from keepalive pings by its ack. */
    static final long DRAIN_PING_DATA = 0x97AC_EF00_1L;

    /** How long to wait for the drain {@code PING} ack before sending the second {@code GOAWAY} anyway. */
    static final long DRAIN_PING_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final Connection handler;
    private final EventExecutor eventLoop;

    /** The maximum age, or 0 for none. */
    private final long maxAgeNanos;

    /** The maximum idle time, or 0 for none. */
    private final long maxIdleNanos;

    /** How long streams may continue after the second GOAWAY, or -1 for no limit. */
    private final long graceMillis;

    private final Runnable idleCheck = this::checkIdle;

    @Nullable
    private ScheduledFuture<?> ageFuture;

    @Nullable
    private ScheduledFuture<?> idleFuture;

    @Nullable
    private ScheduledFuture<?> drainPingTimeout;

    /** When the connection last had no open streams. */
    private long idleSinceNanos;

    /** Whether the drain has started; it runs once. */
    private boolean draining;

    /** Whether the second GOAWAY was sent. */
    private boolean drained;

    /** Whether the connection has closed; nothing more is scheduled. */
    private boolean stopped;

    @Nullable
    private String reason;

    /**
     * Create the limits for a connection. Call {@link #start()} to begin.
     *
     * @param handler the connection
     * @param eventLoop the connection's event loop
     * @param maxAge the maximum age, or null for none
     * @param maxAgeGrace how long streams may continue once drained, or null for no limit
     * @param maxIdle the maximum time with no open streams, or null for none
     */
    MaxConnectionAgeHandler(
            @NonNull final Connection handler,
            @NonNull final EventExecutor eventLoop,
            @Nullable final Duration maxAge,
            @Nullable final Duration maxAgeGrace,
            @Nullable final Duration maxIdle) {
        this.handler = requireNonNull(handler);
        this.eventLoop = requireNonNull(eventLoop);
        this.maxAgeNanos = maxAge == null ? 0 : maxAge.toNanos();
        this.maxIdleNanos = maxIdle == null ? 0 : maxIdle.toNanos();
        this.graceMillis = maxAgeGrace == null ? -1 : maxAgeGrace.toMillis();
    }

    /**
     * Whether any limit is set.
     *
     * @param maxAge the maximum age, or null
     * @param maxIdle the maximum idle time, or null
     * @return true if either is set
     */
    static boolean enabled(@Nullable final Duration maxAge, @Nullable final Duration maxIdle) {
        return maxAge != null || maxIdle != null;
    }

    /** Start the timers. The connection starts with no open streams. */
    void start() {
        if (maxAgeNanos > 0) {
            final long jittered =
                    (long) (maxAgeNanos * ThreadLocalRandom.current().nextDouble(0.9, 1.1));
            ageFuture = eventLoop.schedule(() -> drain("max_age"), jittered, TimeUnit.NANOSECONDS);
        }
        if (maxIdleNanos > 0) {
            idleSinceNanos = System.nanoTime();
            idleFuture = eventLoop.schedule(idleCheck, maxIdleNanos, TimeUnit.NANOSECONDS);
        }
    }

    /** A stream closed. If none are left open, the connection is idle from now. */
    void onStreamClosed(final int openStreams) {
        // Closing the connection closes its streams after stop(): do not arm a timer for a closed connection.
        if (!stopped && maxIdleNanos > 0 && openStreams == 0) {
            idleSinceNanos = System.nanoTime();
            if (idleFuture == null) {
                idleFuture = eventLoop.schedule(idleCheck, maxIdleNanos, TimeUnit.NANOSECONDS);
            }
        }
    }

    /**
     * A {@code PING} ack was read.
     *
     * @param data its payload
     */
    void onPingAck(final long data) {
        if (data == DRAIN_PING_DATA && draining) {
            secondGoAwayAndClose();
        }
    }

    /** Stop every timer. Called when the connection closes. */
    void stop() {
        stopped = true;
        cancel(ageFuture);
        cancel(idleFuture);
        cancel(drainPingTimeout);
        ageFuture = null;
        idleFuture = null;
        drainPingTimeout = null;
    }

    private void checkIdle() {
        idleFuture = null;
        if (stopped || handler.openStreams() > 0) {
            // Busy: checked again when the last stream closes.
            return;
        }
        final long remaining = idleSinceNanos + maxIdleNanos - System.nanoTime();
        if (remaining > 0) {
            idleFuture = eventLoop.schedule(idleCheck, remaining, TimeUnit.NANOSECONDS);
        } else {
            drain("max_idle");
        }
    }

    /** First GOAWAY and the drain PING. Does nothing if already draining or the connection is already closing. */
    private void drain(@NonNull final String drainReason) {
        if (stopped || draining || !handler.isOpenForDrain()) {
            return;
        }
        draining = true;
        reason = drainReason;
        handler.sendGoAway(Integer.MAX_VALUE, drainReason);
        handler.sendPing(DRAIN_PING_DATA);
        drainPingTimeout =
                eventLoop.schedule(this::secondGoAwayAndClose, DRAIN_PING_TIMEOUT_NANOS, TimeUnit.NANOSECONDS);
    }

    private void secondGoAwayAndClose() {
        if (stopped || drained) {
            return;
        }
        drained = true;
        cancel(drainPingTimeout);
        handler.sendGoAway(handler.lastStreamCreated(), requireNonNull(reason));
        handler.closeGracefully(graceMillis);
    }

    private static void cancel(@Nullable final ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }
}
