// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_PROTO;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_PROTO;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.Base64ChunkDecoder;
import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.server.UnsupportedContentTypeException;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Transport-neutral gRPC-Web body codec: content types, base64 text mode, request decoding and the trailer frame.
 * Nothing here blocks or owns threads, so it can be driven by blocking and event-driven transports alike.
 */
public final class GrpcWebCodec {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private GrpcWebCodec() {}

    /** Strips parameters such as {@code ; charset=utf-8} and lower-cases the media type. */
    @NonNull
    private static String mediaType(@NonNull final String contentType) {
        final int parameters = contentType.indexOf(';');
        return (parameters < 0 ? contentType : contentType.substring(0, parameters))
                .trim()
                .toLowerCase(Locale.ROOT);
    }

    /**
     * Whether the content type is one of the supported gRPC-Web content types.
     *
     * @param contentType the request content type, may be null
     * @return true for {@code application/grpc-web} and its {@code +proto}, {@code +json} and base64 text variants
     */
    public static boolean isGrpcWeb(@Nullable final String contentType) {
        if (contentType == null) {
            return false;
        }
        return switch (mediaType(contentType)) {
            case APPLICATION_GRPC_WEB,
                    APPLICATION_GRPC_WEB_PROTO,
                    APPLICATION_GRPC_WEB_JSON,
                    APPLICATION_GRPC_WEB_TEXT,
                    APPLICATION_GRPC_WEB_TEXT_PROTO,
                    APPLICATION_GRPC_WEB_TEXT_JSON -> true;
            default -> false;
        };
    }

    /**
     * Whether the content type selects base64 text mode.
     *
     * @param contentType the content type, may be null
     * @return true for {@code application/grpc-web-text} and its variants
     */
    public static boolean isText(@Nullable final String contentType) {
        return contentType != null && mediaType(contentType).startsWith(APPLICATION_GRPC_WEB_TEXT);
    }

    /**
     * The canonical content type of the response, in the same transfer mode and codec as the request.
     * {@code application/grpc-web} is interpreted as {@code application/grpc-web+proto}.
     *
     * @param requestContentType the request content type
     * @return the canonical content type
     * @throws UnsupportedContentTypeException if it is not a gRPC-Web content type
     */
    @NonNull
    public static String responseContentType(@Nullable final String requestContentType) {
        if (requestContentType == null) {
            throw new UnsupportedContentTypeException("Unsupported gRPC-Web request content type");
        }
        return switch (mediaType(requestContentType)) {
            case APPLICATION_GRPC_WEB, APPLICATION_GRPC_WEB_PROTO -> APPLICATION_GRPC_WEB_PROTO;
            case APPLICATION_GRPC_WEB_TEXT, APPLICATION_GRPC_WEB_TEXT_PROTO -> APPLICATION_GRPC_WEB_TEXT_PROTO;
            case APPLICATION_GRPC_WEB_JSON -> APPLICATION_GRPC_WEB_JSON;
            case APPLICATION_GRPC_WEB_TEXT_JSON -> APPLICATION_GRPC_WEB_TEXT_JSON;
            default -> throw new UnsupportedContentTypeException("Unsupported gRPC-Web request content type");
        };
    }

    /**
     * Build the final frame of a gRPC-Web response, flagged {@link GrpcFramer#TRAILERS_FLAG}, carrying the status
     * trailers as HTTP/1-style header lines.
     *
     * @param status the call status
     * @param message the status message, not yet percent-encoded, or null
     * @return the complete frame, not base64 encoded
     */
    @NonNull
    public static byte[] trailerFrame(@NonNull final GrpcStatus status, @Nullable final String message) {
        final StringBuilder trailers = new StringBuilder()
                .append("grpc-status: ")
                .append(status.ordinal())
                .append("\r\n");
        if (message != null) {
            trailers.append("grpc-message: ").append(percentEncode(message)).append("\r\n");
        }
        return GrpcFramer.frame(
                GrpcFramer.TRAILERS_FLAG, Bytes.wrap(trailers.toString().getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * Percent-encodes a {@code grpc-message} value: UTF-8 bytes other than unreserved ASCII characters
     * ({@code A-Z a-z 0-9 - . _ ~}) become {@code %XX}.
     *
     * @param message the raw message
     * @return the encoded message
     */
    @NonNull
    public static String percentEncode(@NonNull final String message) {
        final byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        final StringBuilder out = new StringBuilder(bytes.length);
        for (final byte b : bytes) {
            final int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '.'
                    || c == '_'
                    || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(HEX[c >>> 4]).append(HEX[c & 0xF]);
            }
        }
        return out.toString();
    }

    /**
     * Prepare a complete frame for writing to the response body.
     *
     * @param text whether the response is in base64 text mode
     * @param framed a complete gRPC frame
     * @return the frame itself in binary mode, its base64 encoding in text mode
     */
    @NonNull
    public static byte[] encodeChunk(final boolean text, @NonNull final byte[] framed) {
        return text ? Base64.getEncoder().encode(framed) : framed;
    }

    /**
     * Decodes a gRPC-Web request body, delivered in chunks of any size, into messages. In text mode the chunks are
     * base64. Not thread-safe.
     */
    public static final class Decoder {
        private final Base64ChunkDecoder base64;
        private final GrpcDeframer deframer;

        /**
         * Create a decoder.
         *
         * @param text whether the body is base64 text
         * @param maxMessageSize the maximum wire and decompressed size of a message
         * @param decompressor decompresses messages that are flagged compressed
         * @param onMessage called once per complete message; may throw {@link GrpcException}
         */
        public Decoder(
                final boolean text,
                final int maxMessageSize,
                @NonNull final GrpcCompression.Decompressor decompressor,
                @NonNull final Consumer<Bytes> onMessage) {
            this.base64 = text ? new Base64ChunkDecoder() : null;
            this.deframer = new GrpcDeframer(maxMessageSize, requireNonNull(decompressor), requireNonNull(onMessage));
        }

        /**
         * Add a chunk of the body.
         *
         * @param bytes the array holding the chunk
         * @param offset the offset of the first byte
         * @param length the number of bytes
         * @throws GrpcException if the data is not valid base64 or a valid, in-limit message
         */
        public void add(@NonNull final byte[] bytes, final int offset, final int length) {
            if (base64 == null) {
                deframer.add(bytes, offset, length);
            } else {
                final byte[] decoded = base64.decode(bytes, offset, length);
                deframer.add(decoded, 0, decoded.length);
            }
        }

        /**
         * Whether a message has been partially received.
         *
         * @return true in the middle of a message
         */
        public boolean isMidMessage() {
            return deframer.isMidMessage();
        }

        /**
         * Called at the normal end of the body.
         *
         * @throws GrpcException with {@link GrpcStatus#INVALID_ARGUMENT} if the body ended mid-message or, in text
         *     mode, mid base64 group
         */
        public void finish() {
            if (base64 != null) {
                base64.finish();
            }
            if (deframer.isMidMessage()) {
                throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Truncated gRPC-Web request message");
            }
        }

        /** Discards unfinished input after cancellation or an I/O failure; no validation is performed. */
        public void abort() {
            if (base64 != null) {
                base64.abort();
            }
            deframer.reset();
        }
    }
}
