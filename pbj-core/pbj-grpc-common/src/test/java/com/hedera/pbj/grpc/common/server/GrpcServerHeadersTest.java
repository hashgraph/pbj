// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.GrpcRequestHeaders;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

class GrpcServerHeadersTest {
    private static GrpcRequestHeaders headers(final Map<String, String> map) {
        return new GrpcRequestHeaders() {
            @Override
            public String get(final String name) {
                return map.get(name);
            }

            @Override
            public List<String> getAll(final String name) {
                return map.containsKey(name) ? List.of(map.get(name).split(",")) : List.of();
            }

            @Override
            public void forEach(final BiConsumer<String, String> action) {
                map.forEach(action);
            }
        };
    }

    @Test
    void normalizesContentTypes() {
        assertThat(GrpcServerHeaders.normalizeContentType("application/grpc")).isEqualTo("application/grpc+proto");
        assertThat(GrpcServerHeaders.normalizeContentType("application/grpc+proto"))
                .isEqualTo("application/grpc+proto");
        assertThat(GrpcServerHeaders.normalizeContentType("application/grpc+json"))
                .isEqualTo("application/grpc+json");
        assertThat(GrpcServerHeaders.normalizeContentType("application/grpc+custom"))
                .isEqualTo("application/grpc+custom");
    }

    @Test
    void rejectsNonGrpcContentTypes() {
        assertThatThrownBy(() -> GrpcServerHeaders.normalizeContentType("text/plain"))
                .isInstanceOf(UnsupportedContentTypeException.class);
        assertThatThrownBy(() -> GrpcServerHeaders.normalizeContentType(null))
                .isInstanceOf(UnsupportedContentTypeException.class);
    }

    @Test
    void unknownRequestEncodingIsUnimplemented() {
        assertThatThrownBy(() -> GrpcServerHeaders.requestDecompressor(headers(Map.of("grpc-encoding", "br"))))
                .isInstanceOfSatisfying(
                        GrpcException.class, e -> assertThat(e.status()).isEqualTo(GrpcStatus.UNIMPLEMENTED));
    }

    @Test
    void missingRequestEncodingIsIdentity() {
        assertThat(GrpcServerHeaders.requestDecompressor(headers(Map.of()))).isNotNull();
    }

    @Test
    void responseEncodingFallsBackToPreferredOrIdentity() {
        assertThat(GrpcServerHeaders.responseEncoding(headers(Map.of()), "identity"))
                .isEqualTo("identity");
    }

    @Test
    void responseEncodingDropsAcceptEncodingParameters() {
        assertThat(GrpcServerHeaders.responseEncoding(
                        headers(Map.of("grpc-accept-encoding", "identity;q=0.5")), "gzip"))
                .isEqualTo("identity");
        assertThat(GrpcServerHeaders.responseEncoding(
                        headers(Map.of("grpc-accept-encoding", "gzip;q=0.1, identity;q=.9")), "zstd"))
                .isEqualTo("gzip");
    }

    @Test
    void metadataDropsGrpcHeaders() {
        final Map<String, String> in = new LinkedHashMap<>();
        in.put("x-user-agent", "a");
        in.put("grpc-timeout", "1S");
        final Map<String, String> metadata = GrpcServerHeaders.metadata(headers(in));
        assertThat(metadata).isEqualTo(Map.of("x-user-agent", "a"));
        assertThatThrownBy(() -> metadata.put("k", "v")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void acceptEncodingHeader() {
        assertThat(GrpcServerHeaders.acceptEncodingHeader(Set.of())).isEqualTo("identity");
        assertThat(GrpcServerHeaders.acceptEncodingHeader(Set.of("gzip"))).isEqualTo("gzip");
    }
}
