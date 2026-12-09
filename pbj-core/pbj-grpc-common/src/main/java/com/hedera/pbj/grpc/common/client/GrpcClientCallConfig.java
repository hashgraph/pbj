// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.client;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.Codec;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Set;

/**
 * The settings of a client that apply to each of its calls.
 *
 * @param authority the {@code :authority} of requests, or null to let the transport omit it
 * @param contentType the request {@code content-type}, such as {@code application/grpc+proto}
 * @param encoding the preferred compression of request messages; {@code identity} is used if no compressor with this
 *     name is registered with {@link com.hedera.pbj.runtime.grpc.GrpcCompression}
 * @param acceptEncodings the compression algorithms accepted for reply messages, sent in {@code grpc-accept-encoding}
 * @param maxMessageSizeBytes the maximum size of a reply message, on the wire and decompressed; a larger reply fails
 *     the call with {@code RESOURCE_EXHAUSTED}
 * @param maxFieldSizeBytes the maximum size of a length-delimited field, passed to the reply codec
 */
public record GrpcClientCallConfig(
        @Nullable String authority,
        @NonNull String contentType,
        @NonNull String encoding,
        @NonNull Set<String> acceptEncodings,
        int maxMessageSizeBytes,
        int maxFieldSizeBytes) {

    /** Validates the settings. */
    public GrpcClientCallConfig {
        requireNonNull(contentType);
        requireNonNull(encoding);
        requireNonNull(acceptEncodings);
        if (maxMessageSizeBytes < 0) {
            throw new IllegalArgumentException("maxMessageSizeBytes must not be negative");
        }
        if (maxFieldSizeBytes < 0) {
            throw new IllegalArgumentException("maxFieldSizeBytes must not be negative");
        }
    }

    /**
     * Create settings that pass {@link Codec#DEFAULT_MAX_SIZE} to the reply codec as the maximum field size.
     *
     * @param authority the {@code :authority} of requests, or null
     * @param contentType the request {@code content-type}
     * @param encoding the preferred compression of request messages
     * @param acceptEncodings the compression algorithms accepted for reply messages
     * @param maxMessageSizeBytes the maximum size of a reply message, on the wire and decompressed
     */
    public GrpcClientCallConfig(
            @Nullable final String authority,
            @NonNull final String contentType,
            @NonNull final String encoding,
            @NonNull final Set<String> acceptEncodings,
            final int maxMessageSizeBytes) {
        this(authority, contentType, encoding, acceptEncodings, maxMessageSizeBytes, Codec.DEFAULT_MAX_SIZE);
    }
}
