// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.nio.charset.StandardCharsets;

/**
 * The response of an {@link HttpRouteHandler}.
 *
 * @param status the HTTP status, 200 to 599
 * @param contentType the {@code content-type}, or null for none
 * @param body the body, sent as is, except for {@code 204} and {@code 304}, which never have a body or
 *     {@code content-length}; must not be changed after the response is returned
 * @param closeConnection whether to close an HTTP/1.1 connection after the response ({@code Connection: close});
 *     ignored on HTTP/2, which has no connection headers
 */
public record HttpRouteResponse(
        int status, @Nullable String contentType, @NonNull byte[] body, boolean closeConnection) {
    /** The content type of text responses. */
    public static final String TEXT_PLAIN = "text/plain; charset=utf-8";

    /** The content type of JSON responses. */
    public static final String APPLICATION_JSON = "application/json";

    /** Validates the arguments. */
    public HttpRouteResponse {
        if (status < 200 || status > 599) {
            throw new IllegalArgumentException("status must be from 200 to 599: " + status);
        }
        requireNonNull(body, "body");
    }

    /**
     * A {@code 200 OK} text response.
     *
     * @param text the body
     * @return the response
     */
    @NonNull
    public static HttpRouteResponse ok(@NonNull final String text) {
        return status(200, text);
    }

    /**
     * A {@code 200 OK} JSON response.
     *
     * @param json the body, UTF-8 JSON
     * @return the response
     */
    @NonNull
    public static HttpRouteResponse json(@NonNull final byte[] json) {
        return new HttpRouteResponse(200, APPLICATION_JSON, json, false);
    }

    /**
     * A text response with any status.
     *
     * @param status the HTTP status
     * @param text the body
     * @return the response
     */
    @NonNull
    public static HttpRouteResponse status(final int status, @NonNull final String text) {
        return new HttpRouteResponse(status, TEXT_PLAIN, text.getBytes(StandardCharsets.UTF_8), false);
    }
}
