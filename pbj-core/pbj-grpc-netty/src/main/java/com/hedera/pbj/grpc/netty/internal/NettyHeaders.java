// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Converts between gRPC and Netty HTTP/2 headers: a {@link GrpcRequestHeaders} view of request headers, and builders
 * for response headers and trailers from pre-built {@link AsciiString} constants.
 */
final class NettyHeaders implements GrpcRequestHeaders {
    static final AsciiString CONTENT_TYPE = AsciiString.cached(GrpcHeaderNames.CONTENT_TYPE);
    static final AsciiString GRPC_ENCODING = AsciiString.cached(GrpcHeaderNames.GRPC_ENCODING);
    static final AsciiString GRPC_ACCEPT_ENCODING = AsciiString.cached(GrpcHeaderNames.GRPC_ACCEPT_ENCODING);
    static final AsciiString GRPC_STATUS = AsciiString.cached(GrpcHeaderNames.GRPC_STATUS);
    static final AsciiString GRPC_MESSAGE = AsciiString.cached(GrpcHeaderNames.GRPC_MESSAGE);
    static final AsciiString POST = AsciiString.cached("POST");
    static final AsciiString STATUS_OK = AsciiString.cached("200");
    static final AsciiString STATUS_NOT_FOUND = AsciiString.cached("404");
    static final AsciiString APPLICATION_GRPC = AsciiString.cached("application/grpc");
    static final AsciiString TEXT_PLAIN = AsciiString.cached("text/plain; charset=utf-8");

    /** The {@code grpc-status} value of each status, indexed by code. */
    private static final AsciiString[] STATUS_CODES = new AsciiString[GrpcStatus.values().length];

    static {
        for (final GrpcStatus status : GrpcStatus.values()) {
            STATUS_CODES[status.ordinal()] = AsciiString.cached(Integer.toString(status.ordinal()));
        }
    }

    /**
     * Trailers with only {@code grpc-status}, for each code. Shared and never modified: Netty only reads headers it
     * encodes, including headers queued behind flow-controlled data.
     */
    private static final Http2Headers[] STATUS_TRAILERS = new Http2Headers[STATUS_CODES.length];

    static {
        for (int code = 0; code < STATUS_CODES.length; code++) {
            STATUS_TRAILERS[code] = new DefaultHttp2Headers(false, 1).add(GRPC_STATUS, STATUS_CODES[code]);
        }
    }

    private final Http2Headers headers;

    /**
     * Create a view of request headers.
     *
     * @param headers the request headers, which must not change while the view is used
     */
    NettyHeaders(@NonNull final Http2Headers headers) {
        this.headers = requireNonNull(headers);
    }

    @Nullable
    @Override
    public String get(@NonNull final String lowerCaseName) {
        final CharSequence value = headers.get(lowerCaseName);
        return value == null ? null : value.toString();
    }

    @NonNull
    @Override
    public List<String> getAll(@NonNull final String lowerCaseName) {
        final List<CharSequence> values = headers.getAll(lowerCaseName);
        if (values.isEmpty()) {
            return List.of();
        }
        final List<String> result = new ArrayList<>(values.size());
        for (final CharSequence value : values) {
            for (final String part : value.toString().split(",")) {
                final String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    @Override
    public void forEach(@NonNull final BiConsumer<String, String> action) {
        for (final Map.Entry<CharSequence, CharSequence> entry : headers) {
            final CharSequence name = entry.getKey();
            if (name.isEmpty() || name.charAt(0) != ':') {
                action.accept(name.toString(), entry.getValue().toString());
            }
        }
    }

    /**
     * Build the response headers of a gRPC call.
     *
     * @param contentType the response content type
     * @param encoding the {@code grpc-encoding} of response messages
     * @param acceptEncoding the {@code grpc-accept-encoding} value
     * @return the headers
     */
    @NonNull
    static Http2Headers responseHeaders(
            @NonNull final String contentType, @NonNull final String encoding, @NonNull final String acceptEncoding) {
        return new DefaultHttp2Headers(false, 4)
                .status(STATUS_OK)
                .add(CONTENT_TYPE, contentType)
                .add(GRPC_ENCODING, encoding)
                .add(GRPC_ACCEPT_ENCODING, acceptEncoding);
    }

    /**
     * Build the trailers that end a gRPC call.
     *
     * @param status the gRPC status
     * @param message the status message, not yet percent-encoded, or null
     * @param trailersOnly whether this is a Trailers-Only response, which also carries {@code :status} and
     *     {@code content-type}
     * @param httpStatus the HTTP status of a Trailers-Only response
     * @return the trailers, which must not be modified: common ones are shared
     */
    @NonNull
    static Http2Headers trailers(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final boolean trailersOnly,
            final int httpStatus) {
        if (!trailersOnly && message == null) {
            return STATUS_TRAILERS[status.ordinal()];
        }
        final Http2Headers trailers = new DefaultHttp2Headers(false, 5);
        if (trailersOnly) {
            trailers.status(httpStatus == 200 ? STATUS_OK : AsciiString.of(Integer.toString(httpStatus)))
                    .add(CONTENT_TYPE, APPLICATION_GRPC);
        }
        trailers.add(GRPC_STATUS, STATUS_CODES[status.ordinal()]);
        if (message != null) {
            trailers.add(GRPC_MESSAGE, GrpcWebCodec.percentEncode(message));
        }
        return trailers;
    }
}
