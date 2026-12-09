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
        /** A plain HTTP route, or {@code 404} if none matches. */
        HTTP_ROUTE
    }

    private static final String APPLICATION_GRPC = "application/grpc";

    private RequestClassifier() {}

    /**
     * Classify a request:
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
     * @return how to serve the request
     */
    @NonNull
    static Kind classify(
            @Nullable final CharSequence method,
            @Nullable final CharSequence path,
            @Nullable final CharSequence contentType,
            @NonNull final GrpcRouter grpcRoutes) {
        if (method == null || !NettyHeaders.POST.contentEquals(method)) {
            return Kind.HTTP_ROUTE;
        }
        if (contentType != null
                && AsciiString.regionMatches(contentType, true, 0, APPLICATION_GRPC, 0, APPLICATION_GRPC.length())) {
            return Kind.GRPC;
        }
        if (path != null && grpcRoutes.lookup(path) != null) {
            return Kind.GRPC;
        }
        return Kind.HTTP_ROUTE;
    }
}
