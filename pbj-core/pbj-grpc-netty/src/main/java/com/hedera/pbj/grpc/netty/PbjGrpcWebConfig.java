// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.web.GrpcWebCors;
import com.hedera.pbj.grpc.common.web.GrpcWebLimits;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Enables <a href="https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-WEB.md">gRPC-Web</a> for a listener's
 * services, so browsers can call them, over HTTP/1.1 and HTTP/2. Immutable. The settings and defaults mirror the
 * Helidon {@code PbjGrpcWebService.Builder}.
 *
 * <p>gRPC-Web requests are recognized by their {@code application/grpc-web*} content type, and CORS preflight requests
 * by {@code OPTIONS} on a gRPC method path. Unary and server-streaming methods are supported; client-streaming and
 * bidirectional methods fail with {@code UNIMPLEMENTED}. Binary and base64 text modes, message compression, deadlines
 * and CORS for an allowlist of origins are supported. Calls run on the same callback executor as native gRPC calls.
 *
 * <p>Server-owned default and maximum timeouts bound every call even when the client sends no deadline. When a call's
 * deadline passes, the request pipeline gets {@code onError(GrpcException(DEADLINE_EXCEEDED))} and an application
 * thread running one of the call's callbacks is interrupted. {@link Builder#maxConcurrentCalls(int)} bounds the calls
 * admitted at once on the listener; a call keeps its admission until its last callback has returned.
 */
public final class PbjGrpcWebConfig {
    /** The request headers browsers are allowed to send by default, see {@link Builder#allowedHeaders}. */
    public static final List<String> DEFAULT_ALLOWED_HEADERS = GrpcWebCors.DEFAULT_ALLOWED_HEADERS;

    /** Allows any origin when passed to {@link Builder#allowedOrigins(String...)}. */
    public static final String ANY_ORIGIN = GrpcWebCors.ANY_ORIGIN;

    /** gRPC-Web with no cross-origin access and the default limits. Declared after the constants it uses. */
    public static final PbjGrpcWebConfig DEFAULT = builder().build();

    private final Set<String> allowedOrigins;
    private final Set<String> allowedHeaders;
    private final GrpcWebLimits limits;
    private final GrpcServiceOptions serviceOptions;

    private PbjGrpcWebConfig(@NonNull final Builder builder) {
        this.allowedOrigins = Set.copyOf(builder.allowedOrigins);
        this.allowedHeaders = new LinkedHashSet<>(builder.allowedHeaders);
        this.limits = new GrpcWebLimits(
                builder.defaultTimeout, builder.maxTimeout, builder.maxConcurrentCalls, builder.forwardCookies);
        this.serviceOptions = builder.serviceOptions;
    }

    /**
     * Create a builder.
     *
     * @return a new builder with the defaults
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Get the normalized origins browsers may call from.
     *
     * @return the origins, possibly {@link #ANY_ORIGIN}; empty if no cross-origin calls are allowed
     */
    @NonNull
    public Set<String> allowedOrigins() {
        return allowedOrigins;
    }

    /**
     * Get the request headers browsers may send on cross-origin calls.
     *
     * @return the lower-case header names, in order
     */
    @NonNull
    public List<String> allowedHeaders() {
        return List.copyOf(allowedHeaders);
    }

    /**
     * Get the lifetime of a call whose client sends no valid timeout.
     *
     * @return the default timeout
     */
    @NonNull
    public Duration defaultTimeout() {
        return limits.defaultTimeout();
    }

    /**
     * Get the maximum lifetime of a call, which clamps client and default timeouts.
     *
     * @return the maximum timeout
     */
    @NonNull
    public Duration maxTimeout() {
        return limits.maxTimeout();
    }

    /**
     * Get the maximum number of gRPC-Web calls admitted at once on a listener.
     *
     * @return the limit
     */
    public int maxConcurrentCalls() {
        return limits.maxConcurrentCalls();
    }

    /**
     * Get whether {@code cookie} headers are passed to services as metadata.
     *
     * @return true if cookies are forwarded
     */
    public boolean forwardCookies() {
        return limits.forwardCookies();
    }

    /**
     * Get the options for gRPC-Web calls, overriding each service's own.
     *
     * @return the options, or null to use each service's options
     */
    @Nullable
    public GrpcServiceOptions serviceOptions() {
        return serviceOptions;
    }

    /**
     * Get the CORS policy.
     *
     * @return a new policy
     */
    @NonNull
    public GrpcWebCors cors() {
        return GrpcWebCors.of(allowedOrigins, allowedHeaders);
    }

    /**
     * Get the timeouts, call limit and cookie setting.
     *
     * @return the limits
     */
    @NonNull
    public GrpcWebLimits limits() {
        return limits;
    }

    /** Builds a {@link PbjGrpcWebConfig}. */
    public static final class Builder {
        private final Set<String> allowedOrigins = new LinkedHashSet<>();
        private final Set<String> allowedHeaders = new LinkedHashSet<>(DEFAULT_ALLOWED_HEADERS);
        private Duration defaultTimeout = GrpcWebLimits.DEFAULTS.defaultTimeout();
        private Duration maxTimeout = GrpcWebLimits.DEFAULTS.maxTimeout();
        private int maxConcurrentCalls = GrpcWebLimits.DEFAULTS.maxConcurrentCalls();
        private boolean forwardCookies = GrpcWebLimits.DEFAULTS.forwardCookies();
        private GrpcServiceOptions serviceOptions;

        private Builder() {}

        /**
         * Add origins, such as {@code "https://example.com"}, that browsers may call from. Use {@link #ANY_ORIGIN} to
         * allow any origin. By default no cross-origin calls are allowed, and no CORS headers are sent.
         *
         * @param origins the serialized {@code http(s)} origins to allow
         * @return this builder
         * @throws IllegalArgumentException if an origin has a path, credentials, query or fragment, or is not
         *     {@code http} or {@code https}
         */
        @NonNull
        public Builder allowedOrigins(@NonNull final String... origins) {
            for (final String origin : origins) {
                allowedOrigins.add(GrpcWebCors.normalizeOrigin(requireNonNull(origin, "origin")));
            }
            return this;
        }

        /**
         * Add request headers that browsers may send on cross-origin calls, in addition to
         * {@link #DEFAULT_ALLOWED_HEADERS}. Custom metadata headers must be added here.
         *
         * @param headers the header names to allow
         * @return this builder
         */
        @NonNull
        public Builder allowedHeaders(@NonNull final String... headers) {
            for (final String header : headers) {
                allowedHeaders.add(requireNonNull(header, "header").toLowerCase(Locale.ROOT));
            }
            return this;
        }

        /**
         * Set whether {@code cookie} headers are passed to services as metadata. Default false. Authorization and
         * custom metadata are always passed; transport and hop-by-hop headers never are. Cookie-based authentication
         * needs CSRF protection in the application in addition to CORS.
         *
         * @param enabled whether to forward cookies
         * @return this builder
         */
        @NonNull
        public Builder forwardCookies(final boolean enabled) {
            this.forwardCookies = enabled;
            return this;
        }

        /**
         * Set the lifetime of a call whose client sends no valid timeout. Default five minutes.
         *
         * @param timeout a positive lifetime, less than 146 years
         * @return this builder
         * @throws IllegalArgumentException if the timeout is out of range
         */
        @NonNull
        public Builder defaultTimeout(@NonNull final Duration timeout) {
            this.defaultTimeout = GrpcWebLimits.checkedTimeout(timeout);
            return this;
        }

        /**
         * Set the maximum lifetime of a call, which clamps client and default timeouts. Default one hour.
         *
         * @param timeout a positive lifetime, less than 146 years
         * @return this builder
         * @throws IllegalArgumentException if the timeout is out of range
         */
        @NonNull
        public Builder maxTimeout(@NonNull final Duration timeout) {
            this.maxTimeout = GrpcWebLimits.checkedTimeout(timeout);
            return this;
        }

        /**
         * Set the maximum number of gRPC-Web calls admitted at once on the listener; more fail with
         * {@code RESOURCE_EXHAUSTED}. Default 1024.
         *
         * @param maximum the positive limit
         * @return this builder
         * @throws IllegalArgumentException if the limit is not positive
         */
        @NonNull
        public Builder maxConcurrentCalls(final int maximum) {
            if (maximum <= 0) {
                throw new IllegalArgumentException("maxConcurrentCalls must be positive");
            }
            this.maxConcurrentCalls = maximum;
            return this;
        }

        /**
         * Set the options of gRPC-Web calls: compression, message size limits and callback executor. Default: each
         * service's own options, as for native gRPC.
         *
         * @param options the options for every service's gRPC-Web calls
         * @return this builder
         */
        @NonNull
        public Builder serviceOptions(@NonNull final GrpcServiceOptions options) {
            this.serviceOptions = requireNonNull(options, "options");
            return this;
        }

        /**
         * Build the configuration.
         *
         * @return the configuration
         */
        @NonNull
        public PbjGrpcWebConfig build() {
            return new PbjGrpcWebConfig(this);
        }
    }
}
