// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.netty.HttpRouteHandler;
import com.hedera.pbj.grpc.netty.HttpRouteRequest;
import com.hedera.pbj.grpc.netty.HttpRouteResponse;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * The plain HTTP routes of a listener, and running their handlers. A route is an exact path, or a prefix written as
 * {@code /prefix/*} that matches {@code /prefix} and every path below it; the longest prefix wins. Immutable.
 */
public final class HttpRouteTable {
    private static final System.Logger LOGGER = System.getLogger(HttpRouteTable.class.getName());

    /** The suffix that marks a route as a prefix. */
    static final String PREFIX_SUFFIX = "/*";

    /** The answer to a path with no route. */
    static final HttpRouteResponse NOT_FOUND = HttpRouteResponse.status(404, "Not Found");

    /** The answer when a handler fails. */
    static final HttpRouteResponse INTERNAL_ERROR = HttpRouteResponse.status(500, "Internal Server Error");

    /** The answer when a request body is over the size limit. */
    static final HttpRouteResponse PAYLOAD_TOO_LARGE = HttpRouteResponse.status(413, "Payload Too Large");

    /** The answer when the server is stopping and cannot run a handler. */
    static final HttpRouteResponse UNAVAILABLE = HttpRouteResponse.status(503, "Service Unavailable");

    private final Map<String, HttpRouteHandler> exact = new HashMap<>();

    /** Prefix routes, each prefix ending in {@code /}, longest first. */
    private final List<Map.Entry<String, HttpRouteHandler>> prefixes = new ArrayList<>();

    /**
     * Create a table.
     *
     * @param routes handlers by exact path or {@code /prefix/*}; paths must start with {@code /}
     */
    public HttpRouteTable(@NonNull final Map<String, HttpRouteHandler> routes) {
        for (final Map.Entry<String, HttpRouteHandler> route : routes.entrySet()) {
            final String path = route.getKey();
            final HttpRouteHandler handler = requireNonNull(route.getValue(), "handler");
            if (path.endsWith(PREFIX_SUFFIX)) {
                prefixes.add(Map.entry(path.substring(0, path.length() - 1), handler));
            } else {
                exact.put(path, handler);
            }
        }
        prefixes.sort(Comparator.comparingInt((Map.Entry<String, HttpRouteHandler> entry) ->
                        entry.getKey().length())
                .reversed());
    }

    /**
     * Find the handler for a path.
     *
     * @param path the request path, without a query string
     * @return the handler, or null if no route matches
     */
    @Nullable
    HttpRouteHandler lookup(@NonNull final String path) {
        final HttpRouteHandler handler = exact.get(path);
        if (handler != null) {
            return handler;
        }
        for (final Map.Entry<String, HttpRouteHandler> prefix : prefixes) {
            final String value = prefix.getKey();
            if (path.startsWith(value) || path.length() == value.length() - 1 && value.startsWith(path)) {
                return prefix.getValue();
            }
        }
        return null;
    }

    /**
     * Get the path of a request target: the part before any query string or fragment.
     *
     * @param target the request target, as in the request line or {@code :path}
     * @return the path
     */
    @NonNull
    static String pathOf(@NonNull final CharSequence target) {
        final String value = target.toString();
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (c == '?' || c == '#') {
                return value.substring(0, i);
            }
        }
        return value;
    }

    /**
     * Answer a request: run its route's handler on {@code executor}, or answer {@code 404} at once if no route
     * matches. {@code respond} is called exactly once, on the executor's thread or on the calling thread.
     *
     * @param request the request
     * @param executor where handlers run; never an event loop
     * @param respond receives the response
     */
    void dispatch(
            @NonNull final HttpRouteRequest request,
            @NonNull final Executor executor,
            @NonNull final Consumer<HttpRouteResponse> respond) {
        final HttpRouteHandler handler = lookup(request.path());
        if (handler == null) {
            respond.accept(NOT_FOUND);
            return;
        }
        try {
            executor.execute(() -> {
                // Respond even if the handler throws an Error, which is rethrown after the 500 is sent.
                HttpRouteResponse response = INTERNAL_ERROR;
                try {
                    response = handle(handler, request);
                } finally {
                    respond.accept(response);
                }
            });
        } catch (final RejectedExecutionException e) {
            respond.accept(UNAVAILABLE);
        }
    }

    /**
     * Check whether a response with a status never has a body or {@code content-length}: {@code 204 No Content} and
     * {@code 304 Not Modified}.
     *
     * @param status the HTTP status
     * @return true if the response has no body
     */
    static boolean isBodyless(final int status) {
        return status == 204 || status == 304;
    }

    /** Run a handler, turning an exception into {@code 500}. An {@code Error} propagates. */
    @NonNull
    private static HttpRouteResponse handle(
            @NonNull final HttpRouteHandler handler, @NonNull final HttpRouteRequest request) {
        try {
            // A null response is a handler bug, answered 500 like any other failure.
            return requireNonNull(handler.handle(request), "HTTP route handler returned null");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.log(WARNING, "HTTP route handler for " + request.path() + " was interrupted", e);
        } catch (final Exception e) {
            LOGGER.log(WARNING, "HTTP route handler for " + request.path() + " failed", e);
        }
        return INTERNAL_ERROR;
    }
}
