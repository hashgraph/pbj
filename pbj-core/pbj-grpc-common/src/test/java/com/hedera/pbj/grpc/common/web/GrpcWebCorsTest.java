// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class GrpcWebCorsTest {
    @ParameterizedTest
    @ValueSource(
            strings = {
                "null",
                "https://example.test/",
                "https://example.test/path",
                "https://user@example.test",
                "https://example.test?q=1",
                "https://example.test#fragment",
                "file:///example",
                "https://example.test:99999"
            })
    void invalidOrOpaqueOriginsAreRejected(final String origin) {
        assertThatThrownBy(() -> GrpcWebCors.of(Set.of(origin))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originsAreNormalizedByCaseAndDefaultPort() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("HTTPS://EXAMPLE.TEST:443", "http://Other.test:80"));
        assertThat(cors.isAllowed("https://example.test")).isTrue();
        assertThat(cors.isAllowed("http://other.test")).isTrue();
        assertThat(cors.isAllowed("https://example.test:8443")).isFalse();
        assertThat(cors.isAllowed("https://unknown.test")).isFalse();
        assertThat(cors.varyOrigin()).isTrue();
    }

    @Test
    void nonDefaultPortIsKept() {
        assertThat(GrpcWebCors.of(Set.of("https://example.test:8443")).isAllowed("https://example.test:8443"))
                .isTrue();
    }

    @Test
    void emptyAllowlistAllowsNothingAndDoesNotVary() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of());
        assertThat(cors.isAllowed("https://example.test")).isFalse();
        assertThat(cors.varyOrigin()).isFalse();
    }

    @Test
    void wildcardAllowsAnyOriginWithoutVaryOrCredentials() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("*"));
        assertThat(cors.isAllowed("https://example.test")).isTrue();
        assertThat(cors.varyOrigin()).isFalse();
        final Map<String, String> headers = new LinkedHashMap<>();
        cors.preflightHeaders("https://example.test", headers::put);
        assertThat(headers)
                .containsEntry("access-control-allow-origin", "*")
                .doesNotContainKey("access-control-allow-credentials");
    }

    @Test
    void responseHeadersEchoTheOriginAndExposeStatusHeaders() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("https://example.test"));
        final Map<String, String> headers = new LinkedHashMap<>();
        cors.responseHeaders("https://example.test", headers::put);
        assertThat(headers)
                .containsEntry("access-control-allow-origin", "https://example.test")
                .containsEntry("access-control-expose-headers", "grpc-status, grpc-message")
                .hasSize(2);
    }

    @Test
    void preflightHeadersListMethodsHeadersAndMaxAge() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("https://example.test"), java.util.List.of("x-custom"));
        final Map<String, String> headers = new LinkedHashMap<>();
        cors.preflightHeaders("https://example.test", headers::put);
        assertThat(headers)
                .containsEntry("access-control-allow-origin", "https://example.test")
                .containsEntry("access-control-allow-methods", "POST, OPTIONS")
                .containsEntry("access-control-allow-headers", "x-custom")
                .containsEntry("access-control-max-age", "86400");
    }

    @Test
    void defaultAllowedHeadersAreUsedByDefault() {
        final Map<String, String> headers = new LinkedHashMap<>();
        GrpcWebCors.of(Set.of("*")).preflightHeaders("https://a.test", headers::put);
        assertThat(headers)
                .containsEntry("access-control-allow-headers", "content-type, x-grpc-web, x-user-agent, grpc-timeout");
    }

    @Test
    void preflightAllowsAListedOriginAndVariesOnOrigin() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("https://example.test"));
        final Map<String, String> headers = new LinkedHashMap<>();
        assertThat(cors.preflight("https://example.test", headers::put)).isEqualTo(GrpcWebCors.PREFLIGHT_ALLOWED);
        assertThat(headers)
                .containsEntry("vary", "Origin")
                .containsEntry("access-control-allow-origin", "https://example.test")
                .containsEntry("access-control-allow-methods", "POST, OPTIONS");
        assertThat(headers.keySet().iterator().next()).isEqualTo("vary");
    }

    @Test
    void preflightForbidsAMissingOrUnlistedOrigin() {
        final GrpcWebCors cors = GrpcWebCors.of(Set.of("https://example.test"));
        final Map<String, String> headers = new LinkedHashMap<>();
        assertThat(cors.preflight(null, headers::put)).isEqualTo(GrpcWebCors.PREFLIGHT_FORBIDDEN);
        assertThat(cors.preflight("https://other.test", headers::put)).isEqualTo(GrpcWebCors.PREFLIGHT_FORBIDDEN);
        assertThat(headers).containsOnlyKeys("vary");
    }

    @Test
    void callHeadersExposeTheStatusOnlyToAnAllowedOrigin() {
        final GrpcWebCors any = GrpcWebCors.of(Set.of(GrpcWebCors.ANY_ORIGIN));
        final Map<String, String> headers = new LinkedHashMap<>();
        any.callHeaders("https://example.test", headers::put);
        assertThat(headers)
                .containsEntry("access-control-allow-origin", "*")
                .containsEntry("access-control-expose-headers", "grpc-status, grpc-message")
                .doesNotContainKey("vary");
        headers.clear();
        GrpcWebCors.of(Set.of("https://example.test")).callHeaders("https://other.test", headers::put);
        assertThat(headers).containsOnlyKeys("vary");
    }
}
