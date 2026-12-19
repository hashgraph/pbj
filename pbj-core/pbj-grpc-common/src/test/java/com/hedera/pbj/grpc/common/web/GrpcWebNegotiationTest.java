// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

final class GrpcWebNegotiationTest {
    private static final String PROTO = "application/grpc-web+proto";
    private static final String TEXT = "application/grpc-web-text+proto";
    private static final String JSON = "application/grpc-web+json";
    private static final String TEXT_JSON = "application/grpc-web-text+json";

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                // request content type | accept | response content type
                "application/grpc-web | | " + PROTO,
                "application/grpc-web-text | | " + TEXT,
                "application/grpc-web+json; charset=utf-8 | | " + JSON,
                PROTO + " | " + TEXT + " | " + TEXT,
                TEXT + " | " + PROTO + " | " + PROTO,
                PROTO + " | " + PROTO + ";q=0.2, " + TEXT + ";q=0.9 | " + TEXT,
                PROTO + " | */* | " + PROTO,
                TEXT + " | application/* | " + TEXT,
                PROTO + " | application/grpc-web-text | " + TEXT,
                JSON + " | application/grpc-web-text+json | " + TEXT_JSON,
                TEXT_JSON + " | " + JSON + " | " + JSON
            })
    void responseKeepsTheCodecAndNegotiatesTheTransferMode(
            final String contentType, final String accept, final String expected) {
        final GrpcWebNegotiation negotiation = GrpcWebNegotiation.negotiate(contentType, accept);
        assertThat(negotiation.rejectHttpStatus()).isZero();
        assertThat(negotiation.contentType()).isEqualTo(expected);
        assertThat(negotiation.textResponse()).isEqualTo(expected.startsWith("application/grpc-web-text"));
        assertThat(negotiation.textRequest()).isEqualTo(contentType.startsWith("application/grpc-web-text"));
    }

    @Test
    void unsupportedContentTypeIs415() {
        final GrpcWebNegotiation negotiation = GrpcWebNegotiation.negotiate("application/json", null);
        assertThat(negotiation.rejectHttpStatus()).isEqualTo(GrpcWebNegotiation.HTTP_UNSUPPORTED_MEDIA_TYPE);
        assertThat(negotiation.rejectMessage()).isNotBlank();
        assertThat(negotiation.contentType()).isEqualTo(PROTO);
        assertThat(GrpcWebNegotiation.negotiate(null, null).rejectHttpStatus()).isEqualTo(415);
    }

    @Test
    void acceptWithoutAGrpcWebTypeIs406() {
        final GrpcWebNegotiation negotiation = GrpcWebNegotiation.negotiate(PROTO, "application/json");
        assertThat(negotiation.rejectHttpStatus()).isEqualTo(GrpcWebNegotiation.HTTP_NOT_ACCEPTABLE);
        assertThat(negotiation.rejectMessage()).isEqualTo(GrpcWebNegotiation.NOT_ACCEPTABLE_MESSAGE);
        // A JSON call cannot be answered as protobuf, even if the client accepts it.
        assertThat(GrpcWebNegotiation.negotiate(JSON, "application/grpc-web").rejectHttpStatus())
                .isEqualTo(GrpcWebNegotiation.HTTP_NOT_ACCEPTABLE);
    }

    @Test
    void bestAcceptedFollowsHelidon() {
        final List<String> candidates = List.of(PROTO, TEXT);
        // The highest quality wins; of equal qualities, the earliest candidate.
        assertThat(GrpcWebNegotiation.bestAccepted(TEXT + ";q=0.5, " + PROTO + ";q=0.5", candidates))
                .isEqualTo(PROTO);
        assertThat(GrpcWebNegotiation.bestAccepted(TEXT + ", " + PROTO + ";q=0.5", candidates))
                .isEqualTo(TEXT);
        // A range of quality zero matches nothing, but does not exclude a candidate another range matches.
        assertThat(GrpcWebNegotiation.bestAccepted(PROTO + ";q=0", candidates)).isNull();
        assertThat(GrpcWebNegotiation.bestAccepted(PROTO + ";q=0, */*;q=0.1", candidates))
                .isEqualTo(PROTO);
        // Matching ignores case; ranges that cannot be parsed are ignored.
        assertThat(GrpcWebNegotiation.bestAccepted("Application/GRPC-WEB-TEXT+PROTO", candidates))
                .isEqualTo(TEXT);
        assertThat(GrpcWebNegotiation.bestAccepted("garbage, " + TEXT + ";q=x, " + PROTO + ";q=0.3", candidates))
                .isEqualTo(PROTO);
    }

    @ParameterizedTest
    @EnumSource(ServiceInterface.MethodType.class)
    void onlyMethodsWithOneRequestMessageCanBeCalled(final ServiceInterface.MethodType type) {
        final ServiceInterface.Method method = new ServiceInterface.Method() {
            @Override
            @NonNull
            public String name() {
                return "Call";
            }

            @Override
            @NonNull
            public ServiceInterface.MethodType type() {
                return type;
            }
        };
        if (type == ServiceInterface.MethodType.CLIENT_STREAMING
                || type == ServiceInterface.MethodType.BIDI_STREAMING) {
            assertThatThrownBy(() -> GrpcWebNegotiation.checkMethodType(method))
                    .isInstanceOf(GrpcException.class)
                    .satisfies(e -> assertThat(((GrpcException) e).status()).isEqualTo(GrpcStatus.UNIMPLEMENTED))
                    .hasMessageContaining("client streaming method Call");
        } else {
            assertThatCode(() -> GrpcWebNegotiation.checkMethodType(method)).doesNotThrowAnyException();
        }
    }
}
