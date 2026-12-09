// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_PROTO;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_PROTO;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.UnsupportedContentTypeException;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.grpc.common.web.GrpcWebCors;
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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * How one gRPC-Web request is answered, negotiated from its headers: the request and response content types and
 * transfer modes (binary or base64 text), the CORS headers of the response, or why the request is rejected before it
 * reaches a service. Also encodes response messages and the trailer frame, and answers CORS preflight requests.
 * Immutable.
 */
final class GrpcWebFormat {
    private static final String ORIGIN = "origin";
    private static final String ACCEPT = "accept";
    private static final String VARY = "vary";
    private static final String VARY_ORIGIN = "Origin";
    private static final int HTTP_NO_CONTENT = 204;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_NOT_ACCEPTABLE = 406;
    private static final int HTTP_UNSUPPORTED_MEDIA_TYPE = 415;

    private final String requestContentType;
    private final boolean textRequest;
    private final String contentType;
    private final boolean textResponse;
    private final int rejectHttpStatus;
    private final String rejectMessage;

    /** The CORS response headers, as alternating lower-case names and values. */
    private final List<String> corsHeaders;

    private GrpcWebFormat(
            @NonNull final String requestContentType,
            final boolean textRequest,
            @NonNull final String contentType,
            final boolean textResponse,
            final int rejectHttpStatus,
            @Nullable final String rejectMessage,
            @NonNull final List<String> corsHeaders) {
        this.requestContentType = requestContentType;
        this.textRequest = textRequest;
        this.contentType = contentType;
        this.textResponse = textResponse;
        this.rejectHttpStatus = rejectHttpStatus;
        this.rejectMessage = rejectMessage;
        this.corsHeaders = corsHeaders;
    }

    /**
     * Negotiate how to answer a gRPC-Web call, as Helidon's {@code PbjGrpcWebService} does. An unsupported request
     * content type is rejected with {@code 415}, and an {@code accept} header that allows no gRPC-Web response type
     * with {@code 406}; both answer in binary {@code application/grpc-web+proto}.
     *
     * @param cors the CORS policy
     * @param headers the request headers
     * @return the format
     */
    @NonNull
    static GrpcWebFormat negotiate(@NonNull final GrpcWebCors cors, @NonNull final GrpcRequestHeaders headers) {
        final List<String> corsHeaders = new ArrayList<>(6);
        if (cors.varyOrigin()) {
            corsHeaders.add(VARY);
            corsHeaders.add(VARY_ORIGIN);
        }
        final String origin = headers.get(ORIGIN);
        if (origin != null && cors.isAllowed(origin)) {
            cors.responseHeaders(origin, (name, value) -> {
                corsHeaders.add(name);
                corsHeaders.add(value);
            });
        }
        final List<String> responseCors = List.copyOf(corsHeaders);
        final String requestType = headers.get(GrpcHeaderNames.CONTENT_TYPE);
        final String canonical;
        try {
            canonical = GrpcWebCodec.responseContentType(requestType);
        } catch (final UnsupportedContentTypeException e) {
            return rejected(HTTP_UNSUPPORTED_MEDIA_TYPE, e.getMessage(), responseCors);
        }
        final boolean textRequest = GrpcWebCodec.isText(requestType);
        final String accept = headers.get(ACCEPT);
        if (accept == null || accept.isBlank()) {
            return new GrpcWebFormat(canonical, textRequest, canonical, textRequest, 0, null, responseCors);
        }
        // Negotiate the transfer mode without changing the protobuf or JSON codec the service sees.
        final boolean json =
                APPLICATION_GRPC_WEB_JSON.equals(canonical) || APPLICATION_GRPC_WEB_TEXT_JSON.equals(canonical);
        final String binary = json ? APPLICATION_GRPC_WEB_JSON : APPLICATION_GRPC_WEB_PROTO;
        final String text = json ? APPLICATION_GRPC_WEB_TEXT_JSON : APPLICATION_GRPC_WEB_TEXT_PROTO;
        final String preferred = textRequest ? text : binary;
        final String alternative = textRequest ? binary : text;
        final List<String> candidates = json
                ? List.of(preferred, alternative)
                : List.of(preferred, alternative, APPLICATION_GRPC_WEB, APPLICATION_GRPC_WEB_TEXT);
        final String accepted = bestAccepted(accept, candidates);
        if (accepted == null) {
            return rejected(HTTP_NOT_ACCEPTABLE, "No supported gRPC-Web response content type in Accept", responseCors);
        }
        final boolean textResponse = accepted.startsWith(APPLICATION_GRPC_WEB_TEXT);
        return new GrpcWebFormat(
                canonical, textRequest, textResponse ? text : binary, textResponse, 0, null, responseCors);
    }

    @NonNull
    private static GrpcWebFormat rejected(
            final int httpStatus, @NonNull final String message, @NonNull final List<String> corsHeaders) {
        return new GrpcWebFormat(
                APPLICATION_GRPC_WEB_PROTO, false, APPLICATION_GRPC_WEB_PROTO, false, httpStatus, message, corsHeaders);
    }

    /**
     * Pick the candidate media type the {@code accept} header prefers: ranges by descending quality, more specific
     * ranges first, and for each range the first candidate it matches. A quality of zero excludes a range.
     *
     * @param accept the {@code accept} header
     * @param candidates the candidates, most preferred first
     * @return the chosen candidate, or null if the header allows none
     */
    @Nullable
    static String bestAccepted(@NonNull final String accept, @NonNull final List<String> candidates) {
        record Range(String type, String subtype, double quality, int specificity) {
            boolean matches(final String mediaType) {
                final int slash = mediaType.indexOf('/');
                return (type.equals("*") || type.equals(mediaType.substring(0, slash)))
                        && (subtype.equals("*") || subtype.equals(mediaType.substring(slash + 1)));
            }
        }
        final List<Range> ranges = new ArrayList<>();
        for (final String part : accept.split(",")) {
            final String[] fields = part.split(";");
            final String mediaRange = fields[0].trim().toLowerCase(Locale.ROOT);
            final int slash = mediaRange.indexOf('/');
            if (slash <= 0 || slash == mediaRange.length() - 1) {
                continue;
            }
            double quality = 1;
            for (int i = 1; i < fields.length; i++) {
                final String parameter = fields[i].trim();
                if (parameter.length() > 2 && parameter.substring(0, 2).equalsIgnoreCase("q=")) {
                    try {
                        quality = Double.parseDouble(parameter.substring(2).trim());
                    } catch (final NumberFormatException e) {
                        quality = 0;
                    }
                }
            }
            final String type = mediaRange.substring(0, slash);
            final String subtype = mediaRange.substring(slash + 1);
            final int specificity = type.equals("*") ? 0 : subtype.equals("*") ? 1 : 2;
            ranges.add(new Range(type, subtype, quality, specificity));
        }
        ranges.sort(Comparator.comparingDouble(Range::quality)
                .reversed()
                .thenComparing(Comparator.comparingInt(Range::specificity).reversed()));
        for (final Range range : ranges) {
            if (range.quality() <= 0) {
                break;
            }
            for (final String candidate : candidates) {
                if (range.matches(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /**
     * Answer a CORS preflight request: {@code 204} with the preflight headers for an allowed origin, otherwise
     * {@code 403}. Both carry {@code Vary: Origin} when the policy depends on the origin.
     *
     * @param cors the CORS policy
     * @param origin the request {@code origin}, or null if absent
     * @param headers receives each lower-case response header name and value
     * @return the HTTP status
     */
    static int preflight(
            @NonNull final GrpcWebCors cors,
            @Nullable final String origin,
            @NonNull final BiConsumer<String, String> headers) {
        if (cors.varyOrigin()) {
            headers.accept(VARY, VARY_ORIGIN);
        }
        if (origin == null || !cors.isAllowed(origin)) {
            return HTTP_FORBIDDEN;
        }
        cors.preflightHeaders(origin, headers);
        return HTTP_NO_CONTENT;
    }

    /**
     * Get the content type the service sees, in {@code RequestOptions}.
     *
     * @return the canonical request content type, such as {@code application/grpc-web+proto}
     */
    @NonNull
    String requestContentType() {
        return requestContentType;
    }

    /**
     * Get whether the request body is base64 text.
     *
     * @return true in text mode
     */
    boolean textRequest() {
        return textRequest;
    }

    /**
     * Get the response content type.
     *
     * @return the content type
     */
    @NonNull
    String contentType() {
        return contentType;
    }

    /**
     * Get the HTTP status of a request rejected before it reaches a service.
     *
     * @return {@code 415} or {@code 406}, or 0 if the request is not rejected
     */
    int rejectHttpStatus() {
        return rejectHttpStatus;
    }

    /**
     * Get why the request is rejected.
     *
     * @return the message, or null if the request is not rejected
     */
    @Nullable
    String rejectMessage() {
        return rejectMessage;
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
        if (textResponse) {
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
                GrpcWebCodec.encodeChunk(textResponse, GrpcWebCodec.trailerFrame(status, message)));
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
        final Http2Headers headers = NettyHeaders.responseHeaders(contentType, encoding, acceptEncoding);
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
                .add(NettyHeaders.CONTENT_TYPE, contentType)
                .add(NettyHeaders.GRPC_STATUS, Integer.toString(status.ordinal()));
        if (message != null) {
            headers.add(NettyHeaders.GRPC_MESSAGE, GrpcWebCodec.percentEncode(message));
        }
        forEachCorsHeader(headers::add);
        return headers;
    }
}
