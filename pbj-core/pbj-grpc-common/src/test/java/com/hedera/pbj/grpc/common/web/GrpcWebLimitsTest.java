// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class GrpcWebLimitsTest {
    private static final long MS = TimeUnit.MILLISECONDS.toNanos(1);

    @Test
    void defaults() {
        assertThat(GrpcWebLimits.DEFAULTS.defaultTimeout()).isEqualTo(Duration.ofMinutes(5));
        assertThat(GrpcWebLimits.DEFAULTS.maxTimeout()).isEqualTo(Duration.ofHours(1));
        assertThat(GrpcWebLimits.DEFAULTS.maxConcurrentCalls()).isEqualTo(1024);
        assertThat(GrpcWebLimits.DEFAULTS.forwardCookies()).isFalse();
    }

    @Test
    void invalidLimitsAreRejected() {
        assertThatThrownBy(() -> new GrpcWebLimits(Duration.ofSeconds(1), Duration.ofSeconds(1), 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GrpcWebLimits(Duration.ZERO, Duration.ofSeconds(1), 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GrpcWebLimits(Duration.ofSeconds(1), Duration.ofSeconds(Long.MAX_VALUE), 1, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "invalid", "99999999H"})
    void missingInvalidAndOversizedClientTimeoutsAreBoundedByServerLimits(final String header) {
        final GrpcWebLimits limits = new GrpcWebLimits(Duration.ofMillis(100), Duration.ofMillis(150), 4, false);
        final long expected = header.equals("99999999H") ? 150 * MS : 100 * MS;
        assertThat(limits.effectiveTimeoutNanos(header.isEmpty() ? null : header))
                .isEqualTo(expected);
    }

    @Test
    void clientTimeoutBelowMaximumIsHonoured() {
        final GrpcWebLimits limits = new GrpcWebLimits(Duration.ofMillis(100), Duration.ofSeconds(1), 4, false);
        assertThat(limits.effectiveTimeoutNanos("20m")).isEqualTo(20 * MS);
    }

    @Test
    void admissionIsBoundedAndReleasable() {
        final GrpcWebLimits.Admission admission =
                new GrpcWebLimits(Duration.ofSeconds(1), Duration.ofSeconds(1), 2, false).newAdmission();
        assertThat(admission.tryAcquire()).isTrue();
        assertThat(admission.tryAcquire()).isTrue();
        assertThat(admission.tryAcquire()).isFalse();
        admission.release();
        assertThat(admission.tryAcquire()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cookiesRequireOptInAndTransportHeadersAreExcluded(final boolean cookies) {
        final Map<String, String> metadata = GrpcWebLimits.filterMetadata(
                headers(Map.of(
                        "cookie", "session=example",
                        "authorization", "Bearer example",
                        "origin", "https://example.test",
                        "host", "example.test",
                        "content-type", "application/grpc-web",
                        "grpc-timeout", "5S",
                        "grpc-encoding", "gzip",
                        "connection", "keep-alive, x-hop",
                        "x-hop", "hop",
                        "x-custom", "custom-value")),
                cookies);
        assertThat(metadata)
                .containsEntry("authorization", "Bearer example")
                .containsEntry("x-custom", "custom-value")
                .doesNotContainKeys(
                        "host", "origin", "content-type", "connection", "grpc-timeout", "grpc-encoding", "x-hop");
        if (cookies) {
            assertThat(metadata).containsEntry("cookie", "session=example");
        } else {
            assertThat(metadata).doesNotContainKey("cookie");
        }
    }

    private static GrpcRequestHeaders headers(final Map<String, String> map) {
        final Map<String, String> copy = new LinkedHashMap<>(map);
        return new GrpcRequestHeaders() {
            @Override
            public String get(final String name) {
                return copy.get(name);
            }

            @Override
            public List<String> getAll(final String name) {
                final String v = copy.get(name);
                return v == null ? List.of() : List.of(v.split("\\s*,\\s*"));
            }

            @Override
            public void forEach(final BiConsumer<String, String> action) {
                copy.forEach(action);
            }
        };
    }
}
