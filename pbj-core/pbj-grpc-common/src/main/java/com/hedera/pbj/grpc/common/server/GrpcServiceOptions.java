// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.compression.GrpcCompressionRegistry;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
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
    static {
        // Register shared algorithms such as zstd before DEFAULT reads the decompressor names.
        GrpcCompressionRegistry.initialize();
    }

    /** Marks that application callbacks run directly on the transport thread. The application must not block. */
    public static final Executor DIRECT_EXECUTOR = Runnable::run;

    /** A live view of the registered decompressor names; decompressors registered later are included. */
    private static final Set<String> LIVE_DECOMPRESSOR_NAMES = GrpcCompression.getDecompressorNames();

    /** The last {@link #acceptEncodingHeader()} computed for {@link #LIVE_DECOMPRESSOR_NAMES}. */
    private static volatile LiveHeader liveHeader = new LiveHeader(-1, GrpcCompression.IDENTITY);

    /**
     * Identity encoding, every registered decompressor (a live view), 10 KiB messages, the transport's default
     * executor.
     */
    public static final GrpcServiceOptions DEFAULT = new GrpcServiceOptions(
            GrpcCompression.IDENTITY,
            LIVE_DECOMPRESSOR_NAMES,
            ServiceInterface.RequestOptions.DEFAULT_MAX_MESSAGE_SIZE_BYTES,
            Map.of(),
            null);

    /**
     * Validates and copies the arguments. Iteration order of {@code acceptEncodings} is kept. The live set of
     * registered decompressor names used by {@link #DEFAULT} is kept as is.
     */
    public GrpcServiceOptions {
        requireNonNull(encoding, "encoding");
        requireNonNull(acceptEncodings, "acceptEncodings");
        if (acceptEncodings != LIVE_DECOMPRESSOR_NAMES && !(acceptEncodings instanceof EncodingSet)) {
            acceptEncodings = new EncodingSet(acceptEncodings);
        }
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

    /**
     * Get the {@code grpc-accept-encoding} response header value for {@link #acceptEncodings()}. Computed once per
     * options instance, or again when a decompressor is registered for the live default set.
     *
     * @return "identity" if there are no accept encodings, otherwise the comma-joined encodings
     */
    @NonNull
    public String acceptEncodingHeader() {
        if (acceptEncodings instanceof final EncodingSet set) {
            return set.header;
        }
        // The live set only grows, so its size identifies its contents.
        final int size = acceptEncodings.size();
        LiveHeader cached = liveHeader;
        if (cached.size != size) {
            cached = new LiveHeader(size, GrpcServerHeaders.acceptEncodingHeader(acceptEncodings));
            liveHeader = cached;
        }
        return cached.value;
    }

    /** A cached header value for the live decompressor name set of a given size. */
    private record LiveHeader(int size, String value) {}

    /** An immutable, ordered copy of accept encodings that carries its pre-built header value. */
    private static final class EncodingSet extends AbstractSet<String> {
        private final Set<String> names;
        private final String header;

        EncodingSet(@NonNull final Set<String> names) {
            this.names = Collections.unmodifiableSet(new LinkedHashSet<>(names));
            this.header = GrpcServerHeaders.acceptEncodingHeader(this.names);
        }

        @Override
        @NonNull
        public Iterator<String> iterator() {
            return names.iterator();
        }

        @Override
        public int size() {
            return names.size();
        }

        @Override
        public boolean contains(final Object o) {
            return names.contains(o);
        }
    }
}
