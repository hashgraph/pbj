// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import com.hedera.pbj.grpc.common.server.GrpcRouter;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.util.AsciiString;

/** Decides how a request on HTTP/1.1 or HTTP/2 is served, from its method, path and content type. */
final class RequestClassifier {
    /** How a request is served. */
    enum Kind {
        /** Native gRPC, which needs HTTP/2. */
        GRPC,
        /** A gRPC-Web call ({@code POST}) or CORS preflight ({@code OPTIONS}). */
        GRPC_WEB,
        /** A plain HTTP route, or {@code 404} if none matches. */
        HTTP_ROUTE
    }

    private static final String APPLICATION_GRPC = "application/grpc";
    private static final String APPLICATION_GRPC_WEB = "application/grpc-web";
    private static final AsciiString OPTIONS = AsciiString.cached("OPTIONS");

    private RequestClassifier() {}

    /**
     * Classify a request. With gRPC-Web enabled:
     * <ol>
     *   <li>{@code OPTIONS} of a gRPC method path: gRPC-Web, which answers the CORS preflight;
     *   <li>{@code POST} with a {@code content-type} starting with {@code application/grpc-web}: gRPC-Web for a gRPC
     *       method path, otherwise an HTTP route, so a call to an unknown method is answered as Helidon does;
     *   <li>on HTTP/1.1, {@code POST} of a gRPC method path with a content type not starting with
     *       {@code application/grpc}: gRPC-Web, which answers {@code 415}.
     * </ol>
     * Otherwise:
     * <ol>
     *   <li>not {@code POST}: an HTTP route, so a {@code GET} of a gRPC path is {@code 404};
     *   <li>a {@code content-type} starting with {@code application/grpc}: gRPC;
     *   <li>a gRPC method path, with another content type: gRPC, which answers {@code 415};
     *   <li>anything else: an HTTP route.
     * </ol>
     *
     * @param method the request method
     * @param path the request path, or null if absent
     * @param contentType the {@code content-type}, or null if absent
     * @param grpcRoutes the listener's gRPC routes
     * @param grpcWeb whether the listener serves gRPC-Web
     * @param http2 whether the request arrived over HTTP/2
     * @return how to serve the request
     */
    @NonNull
    static Kind classify(
            @Nullable final CharSequence method,
            @Nullable final CharSequence path,
            @Nullable final CharSequence contentType,
            @NonNull final GrpcRouter grpcRoutes,
            final boolean grpcWeb,
            final boolean http2) {
        if (method == null) {
            return Kind.HTTP_ROUTE;
        }
        if (!NettyHeaders.POST.contentEquals(method)) {
            return grpcWeb && OPTIONS.contentEquals(method) && isGrpcPath(path, grpcRoutes)
                    ? Kind.GRPC_WEB
                    : Kind.HTTP_ROUTE;
        }
        if (grpcWeb && startsWith(contentType, APPLICATION_GRPC_WEB)) {
            // As on Helidon, where gRPC-Web is served by HTTP routing: a call to no gRPC method is a plain request,
            // normally answered 404.
            return isGrpcPath(path, grpcRoutes) ? Kind.GRPC_WEB : Kind.HTTP_ROUTE;
        }
        if (startsWith(contentType, APPLICATION_GRPC)) {
            return Kind.GRPC;
        }
        if (isGrpcPath(path, grpcRoutes)) {
            return grpcWeb && !http2 ? Kind.GRPC_WEB : Kind.GRPC;
        }
        return Kind.HTTP_ROUTE;
    }

    private static boolean isGrpcPath(@Nullable final CharSequence path, @NonNull final GrpcRouter grpcRoutes) {
        return path != null && grpcRoutes.lookup(path) != null;
    }

    private static boolean startsWith(@Nullable final CharSequence value, @NonNull final String prefix) {
        return value != null && AsciiString.regionMatches(value, true, 0, prefix, 0, prefix.length());
    }
}
