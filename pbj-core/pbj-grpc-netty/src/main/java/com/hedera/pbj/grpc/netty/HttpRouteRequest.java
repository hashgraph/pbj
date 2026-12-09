// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * A read-only view of a plain HTTP request to an {@link HttpRouteHandler}.
 *
 * @param method the request method, for example {@code GET}
 * @param path the request path, without any query string
 * @param protocolVersion {@code "HTTP/1.1"} (or {@code "HTTP/1.0"}) or {@code "HTTP/2.0"}
 * @param headers the request headers, with lower-case names and without HTTP/2 pseudo-headers
 */
public record HttpRouteRequest(
        @NonNull String method,
        @NonNull String path,
        @NonNull String protocolVersion,
        @NonNull GrpcRequestHeaders headers) {
    /** Validates the arguments. */
    public HttpRouteRequest {
        requireNonNull(method, "method");
        requireNonNull(path, "path");
        requireNonNull(protocolVersion, "protocolVersion");
        requireNonNull(headers, "headers");
    }
}
