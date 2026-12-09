// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.grpc.common.web.GrpcWebCors;
import com.hedera.pbj.grpc.common.web.GrpcWebNegotiation;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * How one gRPC-Web request is answered on Netty: the shared {@link GrpcWebNegotiation} of its content types, and the
 * CORS headers of its response. Encodes response messages, the trailer frame and HTTP/2 response headers into Netty
 * buffers. Immutable.
 */
final class GrpcWebFormat {
    private static final String ORIGIN = "origin";
    private static final String ACCEPT = "accept";

    private final GrpcWebNegotiation negotiation;

    /** The CORS response headers, as alternating lower-case names and values. */
    private final List<String> corsHeaders;

    private GrpcWebFormat(@NonNull final GrpcWebNegotiation negotiation, @NonNull final List<String> corsHeaders) {
        this.negotiation = negotiation;
        this.corsHeaders = corsHeaders;
    }

    /**
     * Negotiate how to answer a gRPC-Web call, with the rules shared with Helidon's {@code PbjGrpcWebService}.
     *
     * @param cors the CORS policy
     * @param headers the request headers
     * @return the format
     */
    @NonNull
    static GrpcWebFormat negotiate(@NonNull final GrpcWebCors cors, @NonNull final GrpcRequestHeaders headers) {
        final List<String> corsHeaders = new ArrayList<>(6);
        cors.callHeaders(headers.get(ORIGIN), (name, value) -> {
            corsHeaders.add(name);
            corsHeaders.add(value);
        });
        final List<String> accept = headers.getAll(ACCEPT);
        return new GrpcWebFormat(
                GrpcWebNegotiation.negotiate(
                        headers.get(GrpcHeaderNames.CONTENT_TYPE), accept.isEmpty() ? null : String.join(",", accept)),
                List.copyOf(corsHeaders));
    }

    /**
     * Get the negotiated content types, which the call follows.
     *
     * @return the negotiation
     */
    @NonNull
    GrpcWebNegotiation negotiation() {
        return negotiation;
    }

    /**
     * Get the response content type.
     *
     * @return the content type
     */
    @NonNull
    String contentType() {
        return negotiation.contentType();
    }

    /**
     * Visit the CORS headers of the response.
     *
     * @param out receives each lower-case header name and value
     */
    void forEachCorsHeader(@NonNull final BiConsumer<String, String> out) {
        for (int i = 0; i < corsHeaders.size(); i += 2) {
            out.accept(corsHeaders.get(i), corsHeaders.get(i + 1));
        }
    }

    /**
     * Encode a response message for the body: the 5-byte prefix and payload, base64 encoded in text mode.
     *
     * @param alloc the allocator
     * @param payload the message payload, already compressed if {@code compressed}
     * @param compressed whether the payload is compressed
     * @return a new buffer owned by the caller
     */
    @NonNull
    ByteBuf message(@NonNull final ByteBufAllocator alloc, @NonNull final Bytes payload, final boolean compressed) {
        final int length = (int) payload.length();
        final int size = GrpcDeframer.PREFIX_LENGTH + length;
        if (negotiation.textResponse()) {
            final byte[] frame = new byte[size];
            frame[0] = (byte) (compressed ? 1 : 0);
            frame[1] = (byte) (length >>> 24);
            frame[2] = (byte) (length >>> 16);
            frame[3] = (byte) (length >>> 8);
            frame[4] = (byte) length;
            payload.writeTo(frame, GrpcDeframer.PREFIX_LENGTH);
            return Unpooled.wrappedBuffer(Base64.getEncoder().encode(frame));
        }
        final ByteBuf buf = alloc.buffer(size);
        try {
            buf.writeByte(compressed ? 1 : 0);
            buf.writeInt(length);
            payload.writeTo(buf.nioBuffer(buf.writerIndex(), length));
            buf.writerIndex(buf.writerIndex() + length);
            return buf;
        } catch (final RuntimeException e) {
            buf.release();
            throw e;
        }
    }

    /**
     * Encode the trailer frame that ends a response with messages.
     *
     * @param status the call status
     * @param message the status message, not yet percent-encoded, or null
     * @return a new buffer owned by the caller
     */
    @NonNull
    ByteBuf trailerFrame(@NonNull final GrpcStatus status, @Nullable final String message) {
        return Unpooled.wrappedBuffer(
                GrpcWebCodec.encodeChunk(negotiation.textResponse(), GrpcWebCodec.trailerFrame(status, message)));
    }

    /**
     * Build the HTTP/2 response headers of a call that sends messages.
     *
     * @param encoding the {@code grpc-encoding} of response messages
     * @param acceptEncoding the {@code grpc-accept-encoding} value
     * @return the headers
     */
    @NonNull
    Http2Headers http2Headers(@NonNull final String encoding, @NonNull final String acceptEncoding) {
        final Http2Headers headers = NettyHeaders.responseHeaders(contentType(), encoding, acceptEncoding);
        forEachCorsHeader(headers::add);
        return headers;
    }

    /**
     * Build the HTTP/2 headers of a Trailers-Only response, which carries the status in its headers and has no body.
     *
     * @param status the call status
     * @param message the status message, not yet percent-encoded, or null
     * @param httpStatus the HTTP status
     * @return the headers
     */
    @NonNull
    Http2Headers http2TrailersOnly(
            @NonNull final GrpcStatus status, @Nullable final String message, final int httpStatus) {
        final Http2Headers headers = new DefaultHttp2Headers(false, 8)
                .status(httpStatus == 200 ? NettyHeaders.STATUS_OK : AsciiString.of(Integer.toString(httpStatus)))
                .add(NettyHeaders.CONTENT_TYPE, contentType())
                .add(NettyHeaders.GRPC_STATUS, Integer.toString(status.ordinal()));
        if (message != null) {
            headers.add(NettyHeaders.GRPC_MESSAGE, GrpcWebCodec.percentEncode(message));
        }
        forEachCorsHeader(headers::add);
        return headers;
    }
}
