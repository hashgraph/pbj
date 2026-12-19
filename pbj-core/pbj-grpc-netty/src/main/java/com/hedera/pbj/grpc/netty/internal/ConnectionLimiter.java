// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.Channel;
import java.util.concurrent.atomic.AtomicInteger;

/** Limits the number of open connections on one listener. Thread-safe. */
public final class ConnectionLimiter {
    private final int maxConnections;
    private final AtomicInteger open = new AtomicInteger();

    /**
     * Create a limiter.
     *
     * @param maxConnections the most open connections, or 0 for unlimited
     */
    public ConnectionLimiter(final int maxConnections) {
        if (maxConnections < 0) {
            throw new IllegalArgumentException("maxConnections must not be negative");
        }
        this.maxConnections = maxConnections;
    }

    /**
     * Admit a newly accepted connection, or close it if the listener is at its limit. An admitted connection frees
     * its slot when it closes.
     *
     * @param channel the accepted connection
     * @return true if admitted, false if it was closed
     */
    public boolean admit(@NonNull final Channel channel) {
        if (maxConnections == 0) {
            return true;
        }
        if (open.incrementAndGet() > maxConnections) {
            open.decrementAndGet();
            channel.close();
            return false;
        }
        channel.closeFuture().addListener(_ -> open.decrementAndGet());
        return true;
    }

    /**
     * Get the number of admitted connections that are still open. Always 0 when unlimited.
     *
     * @return the open connection count
     */
    public int openConnections() {
        return open.get();
    }
}
