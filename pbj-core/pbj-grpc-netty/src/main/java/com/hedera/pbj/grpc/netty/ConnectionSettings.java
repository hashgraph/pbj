// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;

/**
 * Keepalive, connection lifetime and write limits for a listener. Durations that may be null are off when null.
 *
 * @param keepAliveTime how long a connection may be quiet before the server sends a {@code PING}; null for never.
 *     Default null (off), so long-lived quiet streams are never probed unless asked for.
 * @param keepAliveTimeout how long to wait for a {@code PING} ack before closing the connection. Default 20 seconds,
 *     as grpc-java.
 * @param permitKeepAliveTime the shortest interval at which clients may send keepalive {@code PING}s; clients that
 *     ping more often get {@code GOAWAY ENHANCE_YOUR_CALM}. Default 5 minutes, as grpc-java.
 * @param permitKeepAliveWithoutCalls whether clients may send keepalive {@code PING}s when no calls are open. Default
 *     false, as grpc-java.
 * @param maxConnectionAge how long a connection may live before it is gracefully closed with {@code GOAWAY}; null
 *     for no limit. Default null, as grpc-java.
 * @param maxConnectionAgeGrace how long calls may continue after {@code maxConnectionAge} (or after
 *     {@code maxConnectionIdle}, for a call that opened as the idle drain began) before the connection is forced
 *     closed; null for no limit. Default null, as grpc-java.
 * @param maxConnectionIdle how long a connection may have no open calls before it is drained and closed; null for no
 *     limit. Default null, as grpc-java.
 * @param writeTimeout how long an application thread may wait for a stream to become writable before the stream is
 *     cancelled. Default 10 seconds.
 * @param maxPendingOutboundBytesPerStream the outbound bytes queued for one stream above which application writes
 *     wait. Default 4 MiB.
 */
public record ConnectionSettings(
        @Nullable Duration keepAliveTime,
        @NonNull Duration keepAliveTimeout,
        @NonNull Duration permitKeepAliveTime,
        boolean permitKeepAliveWithoutCalls,
        @Nullable Duration maxConnectionAge,
        @Nullable Duration maxConnectionAgeGrace,
        @Nullable Duration maxConnectionIdle,
        @NonNull Duration writeTimeout,
        int maxPendingOutboundBytesPerStream) {
    /** The default settings. */
    public static final ConnectionSettings DEFAULT = builder().build();

    /** Validates the arguments. */
    public ConnectionSettings {
        requirePositiveOrNull(keepAliveTime, "keepAliveTime");
        requirePositive(keepAliveTimeout, "keepAliveTimeout");
        requireNonNull(permitKeepAliveTime, "permitKeepAliveTime");
        if (permitKeepAliveTime.isNegative()) {
            throw new IllegalArgumentException("permitKeepAliveTime must not be negative");
        }
        requirePositiveOrNull(maxConnectionAge, "maxConnectionAge");
        if (maxConnectionAgeGrace != null && maxConnectionAgeGrace.isNegative()) {
            throw new IllegalArgumentException("maxConnectionAgeGrace must not be negative");
        }
        requirePositiveOrNull(maxConnectionIdle, "maxConnectionIdle");
        requirePositive(writeTimeout, "writeTimeout");
        if (maxPendingOutboundBytesPerStream <= 0) {
            throw new IllegalArgumentException("maxPendingOutboundBytesPerStream must be positive");
        }
    }

    private static void requirePositive(final Duration duration, final String name) {
        requireNonNull(duration, name);
        requirePositiveOrNull(duration, name);
    }

    private static void requirePositiveOrNull(final Duration duration, final String name) {
        if (duration != null && (duration.isNegative() || duration.isZero())) {
            throw new IllegalArgumentException(name + " must be positive");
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

    /** Builds {@link ConnectionSettings}. Every setting starts at its default. */
    public static final class Builder {
        private Duration keepAliveTime;
        private Duration keepAliveTimeout = Duration.ofSeconds(20);
        private Duration permitKeepAliveTime = Duration.ofMinutes(5);
        private boolean permitKeepAliveWithoutCalls;
        private Duration maxConnectionAge;
        private Duration maxConnectionAgeGrace;
        private Duration maxConnectionIdle;
        private Duration writeTimeout = Duration.ofSeconds(10);
        private int maxPendingOutboundBytesPerStream = 4 * 1024 * 1024;

        private Builder() {}

        /**
         * Set the server keepalive interval.
         *
         * @param time the quiet time before a {@code PING}, or null for never
         * @return this builder
         */
        @NonNull
        public Builder keepAliveTime(@Nullable final Duration time) {
            this.keepAliveTime = time;
            return this;
        }

        /**
         * Set how long to wait for a keepalive {@code PING} ack.
         *
         * @param timeout the timeout
         * @return this builder
         */
        @NonNull
        public Builder keepAliveTimeout(@NonNull final Duration timeout) {
            this.keepAliveTimeout = requireNonNull(timeout, "timeout");
            return this;
        }

        /**
         * Set the shortest interval at which clients may send keepalive {@code PING}s.
         *
         * @param time the interval
         * @return this builder
         */
        @NonNull
        public Builder permitKeepAliveTime(@NonNull final Duration time) {
            this.permitKeepAliveTime = requireNonNull(time, "time");
            return this;
        }

        /**
         * Set whether clients may send keepalive {@code PING}s with no open calls.
         *
         * @param permit true to permit
         * @return this builder
         */
        @NonNull
        public Builder permitKeepAliveWithoutCalls(final boolean permit) {
            this.permitKeepAliveWithoutCalls = permit;
            return this;
        }

        /**
         * Set the maximum connection age.
         *
         * @param age the age, or null for no limit
         * @return this builder
         */
        @NonNull
        public Builder maxConnectionAge(@Nullable final Duration age) {
            this.maxConnectionAge = age;
            return this;
        }

        /**
         * Set the grace period after the maximum connection age.
         *
         * @param grace the grace period, or null for no limit
         * @return this builder
         */
        @NonNull
        public Builder maxConnectionAgeGrace(@Nullable final Duration grace) {
            this.maxConnectionAgeGrace = grace;
            return this;
        }

        /**
         * Set the maximum time a connection may have no open calls.
         *
         * @param idle the idle time, or null for no limit
         * @return this builder
         */
        @NonNull
        public Builder maxConnectionIdle(@Nullable final Duration idle) {
            this.maxConnectionIdle = idle;
            return this;
        }

        /**
         * Set how long an application write may wait for the stream to become writable.
         *
         * @param timeout the timeout
         * @return this builder
         */
        @NonNull
        public Builder writeTimeout(@NonNull final Duration timeout) {
            this.writeTimeout = requireNonNull(timeout, "timeout");
            return this;
        }

        /**
         * Set the per-stream outbound byte limit above which application writes wait.
         *
         * @param bytes the limit, in bytes
         * @return this builder
         */
        @NonNull
        public Builder maxPendingOutboundBytesPerStream(final int bytes) {
            this.maxPendingOutboundBytesPerStream = bytes;
            return this;
        }

        /**
         * Build the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if a setting is out of range
         */
        @NonNull
        public ConnectionSettings build() {
            return new ConnectionSettings(
                    keepAliveTime,
                    keepAliveTimeout,
                    permitKeepAliveTime,
                    permitKeepAliveWithoutCalls,
                    maxConnectionAge,
                    maxConnectionAgeGrace,
                    maxConnectionIdle,
                    writeTimeout,
                    maxPendingOutboundBytesPerStream);
        }
    }
}
