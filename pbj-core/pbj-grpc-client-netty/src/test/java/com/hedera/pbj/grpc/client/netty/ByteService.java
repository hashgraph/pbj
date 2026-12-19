// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Arrays;
import java.util.List;

/**
 * A service of raw byte methods whose behaviour each test supplies. Clients call it with the greeter's message types,
 * so requests arrive as {@code HelloRequest} bytes.
 */
final class ByteService implements ServiceInterface {
    /** Opens a call: returns the request pipeline for the given response pipeline. */
    @FunctionalInterface
    interface Handler {
        Pipeline<? super Bytes> open(ByteMethod method, RequestOptions options, Pipeline<? super Bytes> replies);
    }

    enum ByteMethod implements Method {
        unary(MethodType.UNARY),
        bidi(MethodType.BIDI_STREAMING);

        private final MethodType type;

        ByteMethod(final MethodType type) {
            this.type = type;
        }

        @Override
        public MethodType type() {
            return type;
        }

        /** The full method name, for the client. */
        String fullName() {
            return FULL_NAME + "/" + name();
        }
    }

    static final String FULL_NAME = "test.Bytes";

    private final Handler handler;

    ByteService(final Handler handler) {
        this.handler = handler;
    }

    @NonNull
    @Override
    public String serviceName() {
        return "Bytes";
    }

    @NonNull
    @Override
    public String fullName() {
        return FULL_NAME;
    }

    @NonNull
    @Override
    public List<Method> methods() {
        return Arrays.asList(ByteMethod.values());
    }

    @NonNull
    @Override
    public Pipeline<? super Bytes> open(
            @NonNull final Method method,
            @NonNull final RequestOptions options,
            @NonNull final Pipeline<? super Bytes> replies) {
        return handler.open((ByteMethod) method, options, replies);
    }
}
