// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Socket options and connection limits for a listener.
 *
 * @param backlog the accept queue length of the listening socket ({@code SO_BACKLOG}). Default 1024.
 * @param tcpNoDelay {@code TCP_NODELAY} on accepted sockets. Default true, as grpc-java.
 * @param keepAlive {@code SO_KEEPALIVE} on accepted sockets. Default true.
 * @param receiveBufferSize {@code SO_RCVBUF}, in bytes, set on the listening socket so accepted sockets inherit it
 *     (needed for windows above 64 KiB); 0 leaves the OS default. Default 0.
 * @param sendBufferSize {@code SO_SNDBUF} on accepted sockets, in bytes; 0 leaves the OS default. Default 0.
 * @param maxConnections the most open connections on the listener; sockets accepted past the limit are closed
 *     immediately. 0 means unlimited. Default 0.
 * @param writeBufferLowWaterMark the outbound bytes below which a connection becomes writable again. Default 32 KiB,
 *     as Netty.
 * @param writeBufferHighWaterMark the outbound bytes above which a connection is not writable. Default 64 KiB, as
 *     Netty.
 */
public record SocketSettings(
        int backlog,
        boolean tcpNoDelay,
        boolean keepAlive,
        int receiveBufferSize,
        int sendBufferSize,
        int maxConnections,
        int writeBufferLowWaterMark,
        int writeBufferHighWaterMark) {
    /** The default settings. */
    public static final SocketSettings DEFAULT = builder().build();

    /** Validates the arguments. */
    public SocketSettings {
        if (backlog <= 0) {
            throw new IllegalArgumentException("backlog must be positive");
        }
        if (receiveBufferSize < 0) {
            throw new IllegalArgumentException("receiveBufferSize must not be negative");
        }
        if (sendBufferSize < 0) {
            throw new IllegalArgumentException("sendBufferSize must not be negative");
        }
        if (maxConnections < 0) {
            throw new IllegalArgumentException("maxConnections must not be negative");
        }
        if (writeBufferLowWaterMark <= 0 || writeBufferHighWaterMark < writeBufferLowWaterMark) {
            throw new IllegalArgumentException(
                    "write buffer water marks must be positive and low must not be above high");
        }
    }

    /**
     * Create a builder with every setting at its default.
     *
     * @return a new builder
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    /** Builds {@link SocketSettings}. Every setting starts at its default. */
    public static final class Builder {
        private int backlog = 1024;
        private boolean tcpNoDelay = true;
        private boolean keepAlive = true;
        private int receiveBufferSize;
        private int sendBufferSize;
        private int maxConnections;
        private int writeBufferLowWaterMark = 32 * 1024;
        private int writeBufferHighWaterMark = 64 * 1024;

        private Builder() {}

        /**
         * Set the accept queue length.
         *
         * @param backlog the backlog
         * @return this builder
         */
        @NonNull
        public Builder backlog(final int backlog) {
            this.backlog = backlog;
            return this;
        }

        /**
         * Set {@code TCP_NODELAY}.
         *
         * @param tcpNoDelay true to disable Nagle's algorithm
         * @return this builder
         */
        @NonNull
        public Builder tcpNoDelay(final boolean tcpNoDelay) {
            this.tcpNoDelay = tcpNoDelay;
            return this;
        }

        /**
         * Set {@code SO_KEEPALIVE}.
         *
         * @param keepAlive true to enable TCP keepalive
         * @return this builder
         */
        @NonNull
        public Builder keepAlive(final boolean keepAlive) {
            this.keepAlive = keepAlive;
            return this;
        }

        /**
         * Set {@code SO_RCVBUF}.
         *
         * @param bytes the receive buffer size, or 0 for the OS default
         * @return this builder
         */
        @NonNull
        public Builder receiveBufferSize(final int bytes) {
            this.receiveBufferSize = bytes;
            return this;
        }

        /**
         * Set {@code SO_SNDBUF}.
         *
         * @param bytes the send buffer size, or 0 for the OS default
         * @return this builder
         */
        @NonNull
        public Builder sendBufferSize(final int bytes) {
            this.sendBufferSize = bytes;
            return this;
        }

        /**
         * Set the connection limit.
         *
         * @param connections the most open connections, or 0 for unlimited
         * @return this builder
         */
        @NonNull
        public Builder maxConnections(final int connections) {
            this.maxConnections = connections;
            return this;
        }

        /**
         * Set the write buffer water marks.
         *
         * @param low the low water mark, in bytes
         * @param high the high water mark, in bytes
         * @return this builder
         */
        @NonNull
        public Builder writeBufferWaterMarks(final int low, final int high) {
            this.writeBufferLowWaterMark = low;
            this.writeBufferHighWaterMark = high;
            return this;
        }

        /**
         * Build the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a setting is out of range
         */
        @NonNull
        public SocketSettings build() {
            return new SocketSettings(
                    backlog,
                    tcpNoDelay,
                    keepAlive,
                    receiveBufferSize,
                    sendBufferSize,
                    maxConnections,
                    writeBufferLowWaterMark,
                    writeBufferHighWaterMark);
        }
    }
}
