// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.runtime.Codec;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GrpcClientDefaultsTest {
    private static final class StubClient implements GrpcClient {
        private final GrpcCall<Object, Object> call = new GrpcCall<>() {
            @Override
            public void sendRequest(final Object request, final boolean endOfStream) {}

            @Override
            public void completeRequests() {}
        };
        String recordedMethod;
        int fiveArgCalls;

        @Override
        @SuppressWarnings("unchecked")
        public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
                final String fullMethodName,
                final Codec<RequestT> requestCodec,
                final Codec<ReplyT> replyCodec,
                final Pipeline<ReplyT> pipeline,
                final Map<String, String> metadata) {
            recordedMethod = fullMethodName;
            fiveArgCalls++;
            return (GrpcCall<RequestT, ReplyT>) (GrpcCall<?, ?>) call;
        }

        @Override
        public void close() {}
    }

    @Test
    void cancelDefaultThrows() {
        final GrpcCall<Object, Object> call = new GrpcCall<>() {
            @Override
            public void sendRequest(final Object request, final boolean endOfStream) {}

            @Override
            public void completeRequests() {}
        };
        assertThatThrownBy(call::cancel).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void createCallWithNullDeadlineDelegates() {
        final StubClient client = new StubClient();
        final GrpcCall<Object, Object> result = client.createCall("a.B/c", null, null, null, Map.of(), null);
        assertThat(result).isSameAs(client.call);
        assertThat(client.fiveArgCalls).isEqualTo(1);
        assertThat(client.recordedMethod).isEqualTo("a.B/c");
    }

    @Test
    void createCallWithDeadlineDefaultThrows() {
        final StubClient client = new StubClient();
        assertThatThrownBy(() -> client.createCall("a.B/c", null, null, null, Map.of(), Duration.ofSeconds(1)))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(client.fiveArgCalls).isZero();
    }
}
