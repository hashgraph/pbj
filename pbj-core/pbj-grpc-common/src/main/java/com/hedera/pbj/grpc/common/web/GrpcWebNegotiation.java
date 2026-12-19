// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_PROTO;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_JSON;
import static com.hedera.pbj.runtime.grpc.ServiceInterface.RequestOptions.APPLICATION_GRPC_WEB_TEXT_PROTO;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.UnsupportedContentTypeException;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.List;
import java.util.Locale;

/**
 * The transport-neutral decisions about one gRPC-Web call, made from its request headers before it reaches a service:
 * the request and response content types and transfer modes (binary or base64 text), or why the call is rejected.
 * Shared by every gRPC-Web server transport, so they all answer alike. Immutable.
 *
 * <p>The response keeps the protobuf or JSON codec of the request, and only its transfer mode is negotiated with the
 * {@code accept} header. Without an {@code accept} header the response uses the request's mode.
 */
public final class GrpcWebNegotiation {
    /** The HTTP status of a call whose request content type is not a gRPC-Web content type. */
    public static final int HTTP_UNSUPPORTED_MEDIA_TYPE = 415;

    /** The HTTP status of a call whose {@code accept} header allows no gRPC-Web response content type. */
    public static final int HTTP_NOT_ACCEPTABLE = 406;

    /** The status message of a call rejected with {@link #HTTP_NOT_ACCEPTABLE}. */
    public static final String NOT_ACCEPTABLE_MESSAGE = "No supported gRPC-Web response content type in Accept";

    private final String requestContentType;
    private final boolean textRequest;
    private final String contentType;
    private final boolean textResponse;
    private final int rejectHttpStatus;

    @Nullable
    private final String rejectMessage;

    private GrpcWebNegotiation(
            @NonNull final String requestContentType,
            final boolean textRequest,
            @NonNull final String contentType,
            final boolean textResponse,
            final int rejectHttpStatus,
            @Nullable final String rejectMessage) {
        this.requestContentType = requestContentType;
        this.textRequest = textRequest;
        this.contentType = contentType;
        this.textResponse = textResponse;
        this.rejectHttpStatus = rejectHttpStatus;
        this.rejectMessage = rejectMessage;
    }

    /**
     * Negotiate the content types of a gRPC-Web call. An unsupported request content type is rejected with
     * {@link #HTTP_UNSUPPORTED_MEDIA_TYPE}, and an {@code accept} header that allows no gRPC-Web response type with
     * {@link #HTTP_NOT_ACCEPTABLE}; a rejected call is answered in binary {@code application/grpc-web+proto}.
     *
     * @param contentType the request {@code content-type}, or null if absent
     * @param accept the request {@code accept} header, its values joined with commas, or null if absent
     * @return the negotiated format
     */
    @NonNull
    public static GrpcWebNegotiation negotiate(@Nullable final String contentType, @Nullable final String accept) {
        final String canonical;
        try {
            canonical = GrpcWebCodec.responseContentType(contentType);
        } catch (final UnsupportedContentTypeException e) {
            return rejected(HTTP_UNSUPPORTED_MEDIA_TYPE, e.getMessage());
        }
        final boolean textRequest = GrpcWebCodec.isText(contentType);
        if (accept == null || accept.isBlank()) {
            return new GrpcWebNegotiation(canonical, textRequest, canonical, textRequest, 0, null);
        }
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
            return rejected(HTTP_NOT_ACCEPTABLE, NOT_ACCEPTABLE_MESSAGE);
        }
        final boolean textResponse = accepted.startsWith(APPLICATION_GRPC_WEB_TEXT);
        return new GrpcWebNegotiation(canonical, textRequest, textResponse ? text : binary, textResponse, 0, null);
    }

    @NonNull
    private static GrpcWebNegotiation rejected(final int httpStatus, @NonNull final String message) {
        return new GrpcWebNegotiation(
                APPLICATION_GRPC_WEB_PROTO, false, APPLICATION_GRPC_WEB_PROTO, false, httpStatus, message);
    }

    /**
     * Pick the candidate media type an {@code accept} header prefers, as Helidon's
     * {@code ServerRequestHeaders.bestAccepted} does. Each candidate scores the highest quality of the media ranges
     * that match it, ignoring ranges of quality zero; the highest score wins, and of equal scores the earliest
     * candidate. Media types match case-insensitively, and {@code *} matches any type or subtype. Ranges that cannot
     * be parsed are ignored.
     *
     * @param accept the {@code accept} header, its values joined with commas
     * @param candidates the candidates, most preferred first
     * @return the chosen candidate, or null if the header allows none
     */
    @Nullable
    public static String bestAccepted(@NonNull final String accept, @NonNull final List<String> candidates) {
        requireNonNull(accept);
        final String[] ranges = accept.split(",");
        String best = null;
        double bestQuality = 0;
        for (final String candidate : candidates) {
            final int slash = candidate.indexOf('/');
            final String type = candidate.substring(0, slash);
            final String subtype = candidate.substring(slash + 1);
            for (final String range : ranges) {
                final double quality = quality(range, type, subtype);
                if (quality > bestQuality) {
                    if (quality >= 1) {
                        return candidate;
                    }
                    bestQuality = quality;
                    best = candidate;
                }
            }
        }
        return best;
    }

    /** The quality of a media range if it matches the media type, or 0 if it does not match or cannot be parsed. */
    private static double quality(
            @NonNull final String range, @NonNull final String type, @NonNull final String subtype) {
        final String[] fields = range.split(";");
        final String mediaRange = fields[0].trim().toLowerCase(Locale.ROOT);
        final int slash = mediaRange.indexOf('/');
        if (slash <= 0 || slash == mediaRange.length() - 1) {
            return 0;
        }
        final String rangeType = mediaRange.substring(0, slash);
        final String rangeSubtype = mediaRange.substring(slash + 1);
        if (!(rangeType.equals("*") || rangeType.equals(type))
                || !(rangeSubtype.equals("*") || rangeSubtype.equals(subtype))) {
            return 0;
        }
        double quality = 1;
        for (int i = 1; i < fields.length; i++) {
            final String parameter = fields[i].trim();
            if (parameter.length() > 2 && parameter.substring(0, 2).equalsIgnoreCase("q=")) {
                try {
                    quality = Double.parseDouble(parameter.substring(2).trim());
                } catch (final NumberFormatException e) {
                    return 0;
                }
            }
        }
        return Double.isNaN(quality) ? 0 : quality;
    }

    /**
     * Reject a method gRPC-Web cannot call. gRPC-Web has no client streaming, so client-streaming and bidirectional
     * methods fail with {@link GrpcStatus#UNIMPLEMENTED}.
     *
     * @param method the method
     * @throws GrpcException with {@link GrpcStatus#UNIMPLEMENTED} if the method streams requests
     */
    public static void checkMethodType(@NonNull final ServiceInterface.Method method) {
        final ServiceInterface.MethodType type = method.type();
        if (type == ServiceInterface.MethodType.CLIENT_STREAMING
                || type == ServiceInterface.MethodType.BIDI_STREAMING) {
            throw new GrpcException(
                    GrpcStatus.UNIMPLEMENTED, "gRPC-Web does not support client streaming method " + method.name());
        }
    }

    /**
     * Get the content type the service sees, in its {@code RequestOptions}.
     *
     * @return the canonical request content type, such as {@code application/grpc-web+proto}
     */
    @NonNull
    public String requestContentType() {
        return requestContentType;
    }

    /**
     * Get whether the request body is base64 text.
     *
     * @return true in text mode
     */
    public boolean textRequest() {
        return textRequest;
    }

    /**
     * Get the response content type.
     *
     * @return the content type
     */
    @NonNull
    public String contentType() {
        return contentType;
    }

    /**
     * Get whether the response body is base64 text.
     *
     * @return true in text mode
     */
    public boolean textResponse() {
        return textResponse;
    }

    /**
     * Get the HTTP status of a call rejected before it reaches a service.
     *
     * @return {@link #HTTP_UNSUPPORTED_MEDIA_TYPE} or {@link #HTTP_NOT_ACCEPTABLE}, or 0 if the call is not rejected
     */
    public int rejectHttpStatus() {
        return rejectHttpStatus;
    }

    /**
     * Get why the call is rejected, for its {@code grpc-message}. Its status is
     * {@link GrpcStatus#INVALID_ARGUMENT}.
     *
     * @return the message, or null if the call is not rejected
     */
    @Nullable
    public String rejectMessage() {
        return rejectMessage;
    }
}
