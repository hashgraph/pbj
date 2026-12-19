// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The client ping policy of one connection, as grpc-java's {@code KeepAliveEnforcer}. A ping is a strike if it comes
 * sooner than the permitted interval after the last good ping, or, with no open calls and pings without calls not
 * permitted, sooner than two hours after it. More than {@link #MAX_PING_STRIKES} strikes and the client is told to
 * calm down. Sending response headers or data resets the count, since clients may ping in response to them (for
 * example to measure bandwidth). Not thread-safe: used on the connection's event loop only.
 */
final class KeepAliveEnforcer {
    /** How many bad pings are tolerated before the connection is closed. */
    static final int MAX_PING_STRIKES = 2;

    /** How often a client may ping with no open calls when that is not permitted. */
    static final long IMPLICIT_PERMIT_TIME_NANOS = TimeUnit.HOURS.toNanos(2);

    private final boolean permitWithoutCalls;
    private final long minTimeNanos;
    private final LongSupplier nanoTime;

    /** Whether a good ping was received since the last reset; the first ping after a reset is always good. */
    private boolean hasValidPing;

    private long lastValidPingNanos;
    private int pingStrikes;

    /**
     * Create an enforcer.
     *
     * @param permitWithoutCalls whether clients may ping at the permitted interval with no open calls
     * @param minTimeNanos the shortest permitted interval between pings
     * @param nanoTime the clock, normally {@link System#nanoTime()}
     */
    KeepAliveEnforcer(final boolean permitWithoutCalls, final long minTimeNanos, @NonNull final LongSupplier nanoTime) {
        this.permitWithoutCalls = permitWithoutCalls;
        this.minTimeNanos = minTimeNanos;
        this.nanoTime = requireNonNull(nanoTime);
    }

    /**
     * Record a ping from the client.
     *
     * @param hasOpenCalls whether the connection has open calls
     * @return false if the client has pinged too often and the connection should be closed
     */
    boolean pingAcceptable(final boolean hasOpenCalls) {
        final long now = nanoTime.getAsLong();
        final long minInterval = hasOpenCalls || permitWithoutCalls ? minTimeNanos : IMPLICIT_PERMIT_TIME_NANOS;
        if (!hasValidPing || now - lastValidPingNanos >= minInterval) {
            hasValidPing = true;
            lastValidPingNanos = now;
            return true;
        }
        pingStrikes++;
        return pingStrikes <= MAX_PING_STRIKES;
    }

    /** Forget past pings and strikes. Called when the server sends response headers or data. */
    void resetCounters() {
        hasValidPing = false;
        pingStrikes = 0;
    }
}
