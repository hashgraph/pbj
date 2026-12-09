// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_PROTO;

import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.GrpcRequestHeaders;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Transport-neutral interpretation of the headers of an incoming gRPC request. */
public final class GrpcServerHeaders {
    private GrpcServerHeaders() {}

    /**
     * Validate and normalize a request content type. "application/grpc" is interpreted as "application/grpc+proto".
     *
     * @param contentType the content type without parameters, may be null
     * @return the normalized content type
     * @throws UnsupportedContentTypeException if the content type is not a gRPC content type
     */
    @NonNull
    public static String normalizeContentType(@Nullable final String contentType) {
        final String ct = contentType == null ? "" : contentType;
        return switch (ct) {
            case APPLICATION_GRPC, APPLICATION_GRPC_PROTO -> APPLICATION_GRPC_PROTO;
            case APPLICATION_GRPC_JSON -> APPLICATION_GRPC_JSON;
            default -> {
                if (ct.startsWith(APPLICATION_GRPC)) {
                    yield ct;
                }
                throw new UnsupportedContentTypeException("Unsupported gRPC request content type");
            }
        };
    }

    /**
     * Determine the decompressor for request messages from the "grpc-encoding" header.
     *
     * @param headers the request headers
     * @return the decompressor
     * @throws GrpcException with status UNIMPLEMENTED if the encoding is not supported
     */
    @NonNull
    public static GrpcCompression.Decompressor requestDecompressor(@NonNull final GrpcRequestHeaders headers) {
        final List<String> encodings = headers.getAll(GrpcHeaderNames.GRPC_ENCODING);
        try {
            return GrpcCompression.determineDecompressor(
                    encodings.isEmpty() ? List.of(GrpcCompression.IDENTITY) : encodings);
        } catch (final IllegalStateException ex) {
            throw new GrpcException(GrpcStatus.UNIMPLEMENTED, "Unsupported gRPC request encoding", ex);
        }
    }

    /**
     * Determine the encoding for response messages from the "grpc-accept-encoding" header.
     *
     * @param headers the request headers
     * @param preferred the encoding preferred by the server configuration
     * @return the name of the encoding to use, without any parameters such as {@code ;q=0.5}
     */
    @NonNull
    public static String responseEncoding(@NonNull final GrpcRequestHeaders headers, @NonNull final String preferred) {
        final String encoding = GrpcCompression.determineCompressorName(
                headers.getAll(GrpcHeaderNames.GRPC_ACCEPT_ENCODING), preferred);
        // The chosen entry is returned as the client sent it, which may include parameters.
        final int parameters = encoding.indexOf(';');
        return parameters < 0 ? encoding : encoding.substring(0, parameters).trim();
    }

    /**
     * Extract application metadata: every header except those starting with "grpc-". Values of repeated headers are
     * joined with a comma.
     *
     * @param headers the request headers
     * @return an unmodifiable map of lower-case header names to values
     */
    @NonNull
    public static Map<String, String> metadata(@NonNull final GrpcRequestHeaders headers) {
        final Map<String, String> metadata = new HashMap<>();
        headers.forEach((name, value) -> {
            if (!name.startsWith("grpc-")) {
                metadata.merge(name, value, (a, b) -> a + "," + b);
            }
        });
        return Collections.unmodifiableMap(metadata);
    }

    /**
     * Format the "grpc-accept-encoding" response header value.
     *
     * @param acceptEncodings the encodings the service accepts
     * @return "identity" if empty, otherwise the comma-joined encodings
     */
    @NonNull
    public static String acceptEncodingHeader(@NonNull final Set<String> acceptEncodings) {
        return acceptEncodings.isEmpty() ? GrpcCompression.IDENTITY : String.join(",", acceptEncodings);
    }
}
