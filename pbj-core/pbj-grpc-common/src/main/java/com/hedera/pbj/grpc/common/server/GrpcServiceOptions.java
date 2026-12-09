// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Transport-neutral options for a service registered with a {@link GrpcRouter}.
 *
 * @param encoding the preferred encoding of response messages, such as "identity" or "gzip"
 * @param acceptEncodings the request encodings to advertise in {@code grpc-accept-encoding}
 * @param maxMessageSizeBytes the maximum size of a request message, on the wire and decompressed
 * @param methodMaxMessageSizeBytes per-method overrides of {@code maxMessageSizeBytes}, keyed by method name
 * @param executor the executor for application callbacks; null to use the transport's default, or
 *     {@link #DIRECT_EXECUTOR} to run callbacks on the transport thread
 */
public record GrpcServiceOptions(
        @NonNull String encoding,
        @NonNull Set<String> acceptEncodings,
        int maxMessageSizeBytes,
        @NonNull Map<String, Integer> methodMaxMessageSizeBytes,
        @Nullable Executor executor) {
    /** Marks that application callbacks run directly on the transport thread. The application must not block. */
    public static final Executor DIRECT_EXECUTOR = Runnable::run;

    /** Identity encoding, every registered decompressor, 10 KiB messages, the transport's default executor. */
    public static final GrpcServiceOptions DEFAULT = new GrpcServiceOptions(
            GrpcCompression.IDENTITY,
            GrpcCompression.getDecompressorNames(),
            ServiceInterface.RequestOptions.DEFAULT_MAX_MESSAGE_SIZE_BYTES,
            Map.of(),
            null);

    /** Validates and copies the arguments. Iteration order of {@code acceptEncodings} is kept. */
    public GrpcServiceOptions {
        requireNonNull(encoding, "encoding");
        acceptEncodings = Collections.unmodifiableSet(new LinkedHashSet<>(requireNonNull(acceptEncodings)));
        methodMaxMessageSizeBytes = Map.copyOf(methodMaxMessageSizeBytes);
        if (maxMessageSizeBytes < 0) {
            throw new IllegalArgumentException("maxMessageSizeBytes must not be negative");
        }
        for (final int size : methodMaxMessageSizeBytes.values()) {
            if (size < 0) {
                throw new IllegalArgumentException("methodMaxMessageSizeBytes must not be negative");
            }
        }
    }

    /**
     * Get the maximum request message size for a method.
     *
     * @param methodName the method name
     * @return the method's override if there is one, otherwise {@link #maxMessageSizeBytes()}
     */
    public int maxMessageSizeBytesFor(@NonNull final String methodName) {
        final Integer size = methodMaxMessageSizeBytes.get(methodName);
        return size == null ? maxMessageSizeBytes : size;
    }
}
