// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.grpc.MethodDescriptor;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;

/** A service of raw byte methods whose behaviour each test supplies, with matching io.grpc method descriptors. */
final class ByteService implements ServiceInterface {
    /** Opens a call: returns the request pipeline for the given response pipeline. */
    @FunctionalInterface
    interface Handler {
        Pipeline<? super Bytes> open(ByteMethod method, RequestOptions options, Pipeline<? super Bytes> replies);
    }

    enum ByteMethod implements Method {
        unary(MethodType.UNARY, MethodDescriptor.MethodType.UNARY),
        serverStream(MethodType.SERVER_STREAMING, MethodDescriptor.MethodType.SERVER_STREAMING),
        clientStream(MethodType.CLIENT_STREAMING, MethodDescriptor.MethodType.CLIENT_STREAMING),
        bidi(MethodType.BIDI_STREAMING, MethodDescriptor.MethodType.BIDI_STREAMING);

        private final MethodType type;
        private final MethodDescriptor<byte[], byte[]> descriptor;

        ByteMethod(final MethodType type, final MethodDescriptor.MethodType grpcType) {
            this.type = type;
            this.descriptor = MethodDescriptor.<byte[], byte[]>newBuilder()
                    .setType(grpcType)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName(FULL_NAME, name()))
                    .setRequestMarshaller(BYTES)
                    .setResponseMarshaller(BYTES)
                    .build();
        }

        @Override
        public MethodType type() {
            return type;
        }

        MethodDescriptor<byte[], byte[]> descriptor() {
            return descriptor;
        }
    }

    static final String FULL_NAME = "test.Bytes";

    static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(final byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(final InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    };

    volatile Handler handler;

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
