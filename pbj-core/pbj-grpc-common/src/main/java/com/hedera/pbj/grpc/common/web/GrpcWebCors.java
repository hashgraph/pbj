// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.net.URI;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Transport-neutral CORS policy for gRPC-Web, based on an allowlist of origins. Without an allowlist no CORS headers
 * are produced, so only same-origin pages and non-browser clients can call the service. Credentials are never enabled.
 * Header names passed to the callbacks are lower-case.
 */
public final class GrpcWebCors {
    /** Allows any origin. */
    public static final String ANY_ORIGIN = "*";

    /** The request headers browsers are allowed to send by default. */
    public static final List<String> DEFAULT_ALLOWED_HEADERS =
            List.of("content-type", "x-grpc-web", "x-user-agent", "grpc-timeout");

    /** The response headers browser code may read. */
    private static final String EXPOSED_HEADERS = "grpc-status, grpc-message";

    private static final String ALLOWED_METHODS = "POST, OPTIONS";

    /** The HTTP status of a preflight request from an allowed origin. */
    public static final int PREFLIGHT_ALLOWED = 204;

    /** The HTTP status of a preflight request without an allowed origin. */
    public static final int PREFLIGHT_FORBIDDEN = 403;

    /** How long browsers may cache a preflight response, in seconds. */
    private static final String PREFLIGHT_MAX_AGE = "86400";

    private final Set<String> allowedOrigins;
    private final boolean anyOrigin;
    private final String allowedHeaders;

    private GrpcWebCors(final Set<String> allowedOrigins, final Collection<String> allowedHeaders) {
        this.allowedOrigins = allowedOrigins;
        this.anyOrigin = allowedOrigins.contains(ANY_ORIGIN);
        this.allowedHeaders = String.join(", ", allowedHeaders);
    }

    /**
     * Create a policy that allows the given origins and {@link #DEFAULT_ALLOWED_HEADERS}.
     *
     * @param allowedOrigins serialized {@code http(s)} origins, or {@link #ANY_ORIGIN}
     * @return the policy
     * @throws IllegalArgumentException if an origin is not a serialized HTTP(S) origin
     */
    @NonNull
    public static GrpcWebCors of(@NonNull final Set<String> allowedOrigins) {
        return of(allowedOrigins, DEFAULT_ALLOWED_HEADERS);
    }

    /**
     * Create a policy that allows the given origins and request headers.
     *
     * @param allowedOrigins serialized {@code http(s)} origins, or {@link #ANY_ORIGIN}
     * @param allowedHeaders the lower-case request headers browsers may send
     * @return the policy
     * @throws IllegalArgumentException if an origin is not a serialized HTTP(S) origin
     */
    @NonNull
    public static GrpcWebCors of(
            @NonNull final Set<String> allowedOrigins, @NonNull final Collection<String> allowedHeaders) {
        final Set<String> normalized = new LinkedHashSet<>();
        for (final String origin : allowedOrigins) {
            normalized.add(normalizeOrigin(origin));
        }
        return new GrpcWebCors(Set.copyOf(normalized), List.copyOf(allowedHeaders));
    }

    /**
     * Validate an origin and normalize its scheme and host to lower case and drop a default port.
     *
     * @param origin a serialized origin such as {@code https://example.com}, or {@link #ANY_ORIGIN}
     * @return the normalized origin
     * @throws IllegalArgumentException if the origin has a path, credentials, query or fragment, or is not
     *     {@code http} or {@code https} (including {@code null})
     */
    @NonNull
    public static String normalizeOrigin(@NonNull final String origin) {
        requireNonNull(origin);
        if (ANY_ORIGIN.equals(origin)) {
            return origin;
        }
        final URI uri = URI.create(origin);
        final String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!(scheme.equals("http") || scheme.equals("https"))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                || uri.getPort() > 65535) {
            throw new IllegalArgumentException(
                    "Expected an HTTP(S) origin without credentials, path, query or fragment");
        }
        final int port = uri.getPort();
        final boolean defaultPort =
                port == -1 || (scheme.equals("http") && port == 80) || (scheme.equals("https") && port == 443);
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
    }

    /**
     * Whether a request from the given origin may be served cross-origin.
     *
     * @param origin the value of the request {@code Origin} header
     * @return true if allowed
     */
    public boolean isAllowed(@NonNull final String origin) {
        return anyOrigin || allowedOrigins.contains(origin);
    }

    /**
     * Whether responses depend on the request origin, in which case they must carry {@code Vary: Origin}, including
     * responses to rejected origins.
     *
     * @return true if {@code Vary: Origin} is required
     */
    public boolean varyOrigin() {
        return !allowedOrigins.isEmpty() && !anyOrigin;
    }

    /**
     * Produce the headers of the response to a call from an allowed origin.
     *
     * @param origin the allowed request origin
     * @param out receives each lower-case header name and value
     */
    public void responseHeaders(@NonNull final String origin, @NonNull final BiConsumer<String, String> out) {
        out.accept("access-control-allow-origin", anyOrigin ? ANY_ORIGIN : origin);
        out.accept("access-control-expose-headers", EXPOSED_HEADERS);
    }

    /**
     * Produce the headers of the response to a preflight request from an allowed origin.
     *
     * @param origin the allowed request origin
     * @param out receives each lower-case header name and value
     */
    public void preflightHeaders(@NonNull final String origin, @NonNull final BiConsumer<String, String> out) {
        responseHeaders(origin, out);
        out.accept("access-control-allow-methods", ALLOWED_METHODS);
        out.accept("access-control-allow-headers", allowedHeaders);
        out.accept("access-control-max-age", PREFLIGHT_MAX_AGE);
    }

    /**
     * Produce the CORS headers of a gRPC-Web call's response: {@code vary: Origin} when the policy depends on the
     * origin, then the response headers if the origin is allowed.
     *
     * @param origin the request {@code origin}, or null if absent
     * @param out receives each lower-case header name and value
     */
    public void callHeaders(@Nullable final String origin, @NonNull final BiConsumer<String, String> out) {
        varyHeader(out);
        if (origin != null && isAllowed(origin)) {
            responseHeaders(origin, out);
        }
    }

    /**
     * Answer a CORS preflight request: {@link #PREFLIGHT_ALLOWED} with the preflight headers for an allowed origin,
     * otherwise {@link #PREFLIGHT_FORBIDDEN}. Both carry {@code vary: Origin} when the policy depends on the origin.
     *
     * @param origin the request {@code origin}, or null if absent
     * @param out receives each lower-case header name and value
     * @return the HTTP status of the response
     */
    public int preflight(@Nullable final String origin, @NonNull final BiConsumer<String, String> out) {
        varyHeader(out);
        if (origin == null || !isAllowed(origin)) {
            return PREFLIGHT_FORBIDDEN;
        }
        preflightHeaders(origin, out);
        return PREFLIGHT_ALLOWED;
    }

    private void varyHeader(@NonNull final BiConsumer<String, String> out) {
        if (varyOrigin()) {
            out.accept("vary", "Origin");
        }
    }
}
