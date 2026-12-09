// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the value of the {@code grpc-timeout} header. The specification defines it as:
 *
 * <pre>
 *      Timeout → "grpc-timeout" TimeoutValue TimeoutUnit
 *      TimeoutValue → {positive integer as ASCII string of at most 8 digits}
 *      TimeoutUnit → Hour / Minute / Second / Millisecond / Microsecond / Nanosecond
 *             Hour → "H"
 *             Minute → "M"
 *             Second → "S"
 *             Millisecond → "m"
 *             Microsecond → "u"
 *             Nanosecond → "n"
 * </pre>
 */
public final class GrpcTimeout {
    /** The name of the header carrying the timeout. */
    public static final String HEADER_NAME = "grpc-timeout";

    /** The largest value allowed by the header: at most 8 digits. */
    private static final long MAX_VALUE = 99_999_999L;

    /** The header units, coarsest first, and their sizes in nanoseconds. */
    private static final String[] UNITS = {"H", "M", "S", "m", "u", "n"};

    private static final long[] UNIT_NANOS = {
        TimeUnit.HOURS.toNanos(1),
        TimeUnit.MINUTES.toNanos(1),
        TimeUnit.SECONDS.toNanos(1),
        TimeUnit.MILLISECONDS.toNanos(1),
        TimeUnit.MICROSECONDS.toNanos(1),
        1
    };

    /** The regular expression used to parse the grpc-timeout header. */
    private static final Pattern GRPC_TIMEOUT_PATTERN = Pattern.compile("(\\d{1,8})([HMSmun])");

    private GrpcTimeout() {}

    /**
     * Parses a {@code grpc-timeout} header value.
     *
     * @param timeout the header value
     * @return the timeout in nanoseconds, or empty if the value is not valid, in which case the timeout should be
     *     ignored
     */
    @NonNull
    public static OptionalLong parseNanos(@NonNull final String timeout) {
        final Matcher matcher = GRPC_TIMEOUT_PATTERN.matcher(timeout);
        if (!matcher.matches()) {
            return OptionalLong.empty();
        }
        final int num = Integer.parseInt(matcher.group(1));
        final TimeUnit unit =
                switch (matcher.group(2)) {
                    case "H" -> TimeUnit.HOURS;
                    case "M" -> TimeUnit.MINUTES;
                    case "S" -> TimeUnit.SECONDS;
                    case "m" -> TimeUnit.MILLISECONDS;
                    case "u" -> TimeUnit.MICROSECONDS;
                    // The pattern only allows "n" here
                    default -> TimeUnit.NANOSECONDS;
                };
        return OptionalLong.of(TimeUnit.NANOSECONDS.convert(num, unit));
    }

    /**
     * Formats a timeout as a {@code grpc-timeout} header value. The coarsest unit that represents the timeout exactly
     * in at most 8 digits is used, for example {@code "1500m"}; otherwise the finest unit that fits, rounded up so the
     * server never sees a shorter timeout than requested.
     *
     * @param nanos the timeout in nanoseconds; values below 1 are sent as {@code "1n"}
     * @return the header value
     */
    @NonNull
    public static String toHeaderValue(final long nanos) {
        final long timeout = Math.max(1, nanos);
        for (int i = 0; i < UNITS.length; i++) {
            if (timeout % UNIT_NANOS[i] == 0 && timeout / UNIT_NANOS[i] <= MAX_VALUE) {
                return timeout / UNIT_NANOS[i] + UNITS[i];
            }
        }
        for (int i = UNITS.length - 1; i >= 0; i--) {
            final long value = Math.ceilDiv(timeout, UNIT_NANOS[i]);
            if (value <= MAX_VALUE) {
                return value + UNITS[i];
            }
        }
        // Unreachable: Long.MAX_VALUE nanoseconds is about 2.6 million hours.
        return MAX_VALUE + "H";
    }
}
