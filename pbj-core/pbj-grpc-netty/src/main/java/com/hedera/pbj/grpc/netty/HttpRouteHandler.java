// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Answers plain HTTP requests on a route of a {@link PbjListener}, for example health and status endpoints. Called
 * on the server's offload pool, never on an event loop, so it may block. Meant for small requests: the request body
 * is not passed on, and one larger than the listener's {@code maxMessageSizeBytes} is answered {@code 413}.
 */
@FunctionalInterface
public interface HttpRouteHandler {
    /**
     * Answer a request.
     *
     * @param request the request
     * @return the response
     * @throws Exception on failure, which is answered {@code 500 Internal Server Error}
     */
    @NonNull
    HttpRouteResponse handle(@NonNull HttpRouteRequest request) throws Exception;
}
