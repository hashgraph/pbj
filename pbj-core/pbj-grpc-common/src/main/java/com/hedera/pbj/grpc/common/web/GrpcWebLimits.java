// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.GrpcTimeout;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * Server-owned limits for gRPC-Web calls, which bound retention even when a client omits a deadline, and the
 * filtering of request headers into application metadata.
 *
 * <p>The record is immutable configuration and may be shared. Admission state lives in the {@link Admission} created
 * by {@link #newAdmission()}, one per service instance.
 *
 * @param defaultTimeout the lifetime used when the client sends no valid timeout
 * @param maxTimeout the maximum lifetime, clamping client and default timeouts
 * @param maxConcurrentCalls the maximum number of concurrently admitted calls per service instance
 * @param forwardCookies whether {@code cookie} headers are forwarded as metadata
 */
public record GrpcWebLimits(
        @NonNull Duration defaultTimeout,
        @NonNull Duration maxTimeout,
        int maxConcurrentCalls,
        boolean forwardCookies) {

    /** Five minute default, one hour maximum, 1024 concurrent calls, no cookies. */
    public static final GrpcWebLimits DEFAULTS =
            new GrpcWebLimits(Duration.ofMinutes(5), Duration.ofHours(1), 1024, false);

    /** Request headers that are not application metadata: protocol, routing and hop-by-hop headers. */
    private static final Set<String> TRANSPORT_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "host",
            "origin",
            "content-type",
            "content-length",
            "accept",
            "accept-encoding",
            "accept-language",
            "referer",
            "user-agent",
            "x-grpc-web",
            "x-user-agent");

    /**
     * Validates the limits.
     *
     * @throws IllegalArgumentException if a timeout is not positive and less than 146 years, or the call limit is not
     *     positive
     */
    public GrpcWebLimits {
        checkedTimeout(defaultTimeout);
        checkedTimeout(maxTimeout);
        if (maxConcurrentCalls <= 0) {
            throw new IllegalArgumentException("maxConcurrentCalls must be positive");
        }
    }

    /**
     * Validates a timeout.
     *
     * @param timeout the timeout
     * @return the timeout
     * @throws IllegalArgumentException if it is not positive and less than 146 years
     */
    @NonNull
    public static Duration checkedTimeout(@NonNull final Duration timeout) {
        requireNonNull(timeout);
        try {
            if (timeout.toNanos() <= 0 || timeout.toNanos() >= Long.MAX_VALUE / 2) {
                throw new IllegalArgumentException("Timeout must be positive and less than 146 years");
            }
        } catch (final ArithmeticException e) {
            throw new IllegalArgumentException("Timeout is too large", e);
        }
        return timeout;
    }

    /**
     * Create the admission counter for one service instance.
     *
     * @return a counter allowing {@link #maxConcurrentCalls()} concurrent calls
     */
    @NonNull
    public Admission newAdmission() {
        return new Admission(maxConcurrentCalls);
    }

    /**
     * Combine the client deadline with the server-owned default and maximum lifetimes.
     *
     * @param grpcTimeoutHeader the {@code grpc-timeout} request header, or null if absent; invalid values are ignored
     * @return the lifetime of the call in nanoseconds, from now
     */
    public long effectiveTimeoutNanos(@Nullable final String grpcTimeoutHeader) {
        final OptionalLong requested =
                grpcTimeoutHeader == null ? OptionalLong.empty() : GrpcTimeout.parseNanos(grpcTimeoutHeader);
        return Math.min(maxTimeout.toNanos(), requested.orElse(defaultTimeout.toNanos()));
    }

    /**
     * Select the request headers that are passed to the application as metadata. Excluded are protocol, routing and
     * hop-by-hop headers, headers named by {@code connection}, all {@code grpc-*} headers, and cookies unless
     * forwarded. Authorization and custom headers are kept.
     *
     * @param headers the request headers
     * @param forwardCookies whether {@code cookie} is forwarded
     * @return the metadata with lower-case names; repeated headers are joined with a comma
     */
    @NonNull
    public static Map<String, String> filterMetadata(
            @NonNull final GrpcRequestHeaders headers, final boolean forwardCookies) {
        final Set<String> connectionHeaders = Set.copyOf(headers.getAll("connection").stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .toList());
        final Map<String, String> metadata = new HashMap<>();
        headers.forEach((rawName, value) -> {
            final String name = rawName.toLowerCase(Locale.ROOT);
            if (!name.startsWith("grpc-")
                    && !TRANSPORT_HEADERS.contains(name)
                    && !connectionHeaders.contains(name)
                    && (forwardCookies || !name.equals("cookie"))) {
                metadata.merge(name, value, (a, b) -> a + "," + b);
            }
        });
        return Map.copyOf(metadata);
    }

    /** Bounds the calls admitted concurrently. Non-blocking and thread-safe. */
    public static final class Admission {
        private final Semaphore permits;

        private Admission(final int maxConcurrentCalls) {
            this.permits = new Semaphore(maxConcurrentCalls);
        }

        /**
         * Try to admit a call without blocking.
         *
         * @return true if admitted, in which case {@link #release()} must be called exactly once
         */
        public boolean tryAcquire() {
            return permits.tryAcquire();
        }

        /** Release the admission of a finished call. */
        public void release() {
            permits.release();
        }
    }
}
