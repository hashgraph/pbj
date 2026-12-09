// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.internal.HttpRouteTable;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One bound server socket with its own services, plain HTTP routes and settings. Immutable. A server can have
 * several listeners, for example one plaintext and one TLS port.
 */
public final class PbjListener {
    private final String name;
    private final InetSocketAddress address;
    private final CallbackMode callbackMode;
    private final Http2Settings http2;
    private final SocketSettings socket;
    private final ConnectionSettings connection;
    private final int maxMessageSizeBytes;
    private final PbjTlsConfig tls;
    private final PbjGrpcWebConfig grpcWeb;
    private final GrpcRouter router;
    private final HttpRouteTable httpRoutes;

    private PbjListener(@NonNull final Builder builder) {
        this.name = builder.name;
        this.address = builder.address;
        this.callbackMode = builder.callbackMode;
        this.http2 = builder.http2;
        this.socket = builder.socket;
        this.connection = builder.connection;
        this.maxMessageSizeBytes = builder.maxMessageSizeBytes;
        this.tls = builder.tls;
        this.grpcWeb = builder.grpcWeb;
        final GrpcRouter.Builder routes = GrpcRouter.builder();
        for (final Registration registration : builder.services) {
            routes.service(
                    registration.service(),
                    registration.options() != null ? registration.options() : defaultOptions(maxMessageSizeBytes));
        }
        this.router = routes.build();
        this.httpRoutes = new HttpRouteTable(builder.httpRoutes);
    }

    /** Options for a service registered without its own: the defaults, with this listener's message size limit. */
    private static GrpcServiceOptions defaultOptions(final int maxMessageSizeBytes) {
        final GrpcServiceOptions defaults = GrpcServiceOptions.DEFAULT;
        if (maxMessageSizeBytes == defaults.maxMessageSizeBytes()) {
            return defaults;
        }
        return new GrpcServiceOptions(
                defaults.encoding(), defaults.acceptEncodings(), maxMessageSizeBytes, Map.of(), null);
    }

    /**
     * Create a builder.
     *
     * @param name the listener's name, unique within a server, used to look up its port
     * @return a new builder
     */
    @NonNull
    public static Builder builder(@NonNull final String name) {
        return new Builder(name);
    }

    /**
     * Get the listener's name.
     *
     * @return the name
     */
    @NonNull
    public String name() {
        return name;
    }

    /**
     * Get the address to bind. Port 0 binds an ephemeral port; see {@link PbjNettyServer#port(String)}.
     *
     * @return the address
     */
    @NonNull
    public InetSocketAddress address() {
        return address;
    }

    /**
     * Get the callback mode for this listener's services.
     *
     * @return the callback mode, or null to use the server's
     */
    @Nullable
    public CallbackMode callbackMode() {
        return callbackMode;
    }

    /**
     * Get the HTTP/2 settings.
     *
     * @return the settings
     */
    @NonNull
    public Http2Settings http2() {
        return http2;
    }

    /**
     * Get the socket settings.
     *
     * @return the settings
     */
    @NonNull
    public SocketSettings socket() {
        return socket;
    }

    /**
     * Get the connection settings.
     *
     * @return the settings
     */
    @NonNull
    public ConnectionSettings connection() {
        return connection;
    }

    /**
     * Get the maximum request message size for services registered without their own options.
     *
     * @return the size, in bytes
     */
    public int maxMessageSizeBytes() {
        return maxMessageSizeBytes;
    }

    /**
     * Get the TLS configuration.
     *
     * @return the configuration, or null if the listener is plaintext
     */
    @Nullable
    public PbjTlsConfig tls() {
        return tls;
    }

    /**
     * Get the gRPC-Web configuration.
     *
     * @return the configuration, or null if gRPC-Web is not served
     */
    @Nullable
    public PbjGrpcWebConfig grpcWeb() {
        return grpcWeb;
    }

    /** Get the routes to this listener's services. */
    @NonNull
    GrpcRouter router() {
        return router;
    }

    /** Get the plain HTTP routes. */
    @NonNull
    HttpRouteTable httpRoutes() {
        return httpRoutes;
    }

    @Override
    public String toString() {
        return "PbjListener[" + name + " " + address + "]";
    }

    /** A service and its options, or null options to use the listener's defaults. */
    private record Registration(ServiceInterface service, GrpcServiceOptions options) {}

    /** Builds a {@link PbjListener}. */
    public static final class Builder {
        private final String name;
        private final List<Registration> services = new ArrayList<>();
        private final Map<String, HttpRouteHandler> httpRoutes = new LinkedHashMap<>();
        private InetSocketAddress address;
        private CallbackMode callbackMode;
        private Http2Settings http2 = Http2Settings.DEFAULT;
        private SocketSettings socket = SocketSettings.DEFAULT;
        private ConnectionSettings connection = ConnectionSettings.DEFAULT;
        private int maxMessageSizeBytes = ServiceInterface.RequestOptions.DEFAULT_MAX_MESSAGE_SIZE_BYTES;
        private PbjTlsConfig tls;
        private PbjGrpcWebConfig grpcWeb;

        private Builder(@NonNull final String name) {
            requireNonNull(name, "name");
            if (name.isBlank()) {
                throw new IllegalArgumentException("name must not be blank");
            }
            this.name = name;
        }

        /**
         * Set the address to bind. Required.
         *
         * @param address the address; port 0 for an ephemeral port
         * @return this builder
         */
        @NonNull
        public Builder bind(@NonNull final InetSocketAddress address) {
            this.address = requireNonNull(address, "address");
            return this;
        }

        /**
         * Add a service with default options and this listener's {@link #maxMessageSizeBytes(int)}.
         *
         * @param service the service
         * @return this builder
         */
        @NonNull
        public Builder service(@NonNull final ServiceInterface service) {
            services.add(new Registration(requireNonNull(service, "service"), null));
            return this;
        }

        /**
         * Add a service with its own options. Its options' executor, if set, overrides the listener's and server's
         * callback mode.
         *
         * @param service the service
         * @param options the service's options
         * @return this builder
         */
        @NonNull
        public Builder service(@NonNull final ServiceInterface service, @NonNull final GrpcServiceOptions options) {
            services.add(new Registration(requireNonNull(service, "service"), requireNonNull(options, "options")));
            return this;
        }

        /**
         * Add a plain HTTP route, for example a health or status endpoint, served on HTTP/1.1 and HTTP/2 for any
         * method. A path ending in {@code /*} is a prefix: {@code /statusz/*} matches {@code /statusz} and every path
         * below it, and the longest matching prefix wins over shorter ones; an exact path wins over any prefix. Paths
         * are matched without their query string. Requests that match no route are answered {@code 404}; a
         * {@code GET} of a gRPC method path is too. Handlers run on the offload pool, never an event loop, so they may
         * block: on the listener's or server's offload executor, or the server's own pool if callbacks are
         * {@link CallbackMode#DIRECT}.
         *
         * @param pathOrPrefix the path, or a prefix ending in {@code /*}; must start with {@code /}
         * @param handler the handler
         * @return this builder
         * @throws IllegalArgumentException if the path does not start with {@code /}, or already has a route
         */
        @NonNull
        public Builder httpRoute(@NonNull final String pathOrPrefix, @NonNull final HttpRouteHandler handler) {
            requireNonNull(pathOrPrefix, "pathOrPrefix");
            requireNonNull(handler, "handler");
            if (!pathOrPrefix.startsWith("/")) {
                throw new IllegalArgumentException("HTTP route must start with '/': " + pathOrPrefix);
            }
            if (httpRoutes.putIfAbsent(pathOrPrefix, handler) != null) {
                throw new IllegalArgumentException("duplicate HTTP route " + pathOrPrefix);
            }
            return this;
        }

        /**
         * Set where application callbacks run for this listener's services. Default: the server's callback mode.
         *
         * @param callbackMode the callback mode
         * @return this builder
         */
        @NonNull
        public Builder callbackMode(@NonNull final CallbackMode callbackMode) {
            this.callbackMode = requireNonNull(callbackMode, "callbackMode");
            return this;
        }

        /**
         * Set the HTTP/2 settings. Default {@link Http2Settings#DEFAULT}.
         *
         * @param http2 the settings
         * @return this builder
         */
        @NonNull
        public Builder http2(@NonNull final Http2Settings http2) {
            this.http2 = requireNonNull(http2, "http2");
            return this;
        }

        /**
         * Set the socket settings. Default {@link SocketSettings#DEFAULT}.
         *
         * @param socket the settings
         * @return this builder
         */
        @NonNull
        public Builder socket(@NonNull final SocketSettings socket) {
            this.socket = requireNonNull(socket, "socket");
            return this;
        }

        /**
         * Set the connection settings. Default {@link ConnectionSettings#DEFAULT}.
         *
         * @param connection the settings
         * @return this builder
         */
        @NonNull
        public Builder connection(@NonNull final ConnectionSettings connection) {
            this.connection = requireNonNull(connection, "connection");
            return this;
        }

        /**
         * Set the maximum request message size, on the wire and decompressed, for services added without their own
         * options. Default {@link ServiceInterface.RequestOptions#DEFAULT_MAX_MESSAGE_SIZE_BYTES}.
         *
         * @param bytes the size, in bytes
         * @return this builder
         */
        @NonNull
        public Builder maxMessageSizeBytes(final int bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException("maxMessageSizeBytes must not be negative");
            }
            this.maxMessageSizeBytes = bytes;
            return this;
        }

        /**
         * Serve TLS on this listener, with ALPN choosing HTTP/2 or HTTP/1.1. Default: plaintext, where HTTP/2 is
         * served with prior knowledge or after an HTTP/1.1 {@code Upgrade: h2c}.
         *
         * @param tls the TLS configuration
         * @return this builder
         */
        @NonNull
        public Builder tls(@NonNull final PbjTlsConfig tls) {
            this.tls = requireNonNull(tls, "tls");
            return this;
        }

        /**
         * Serve gRPC-Web for this listener's services, over HTTP/1.1 and HTTP/2, next to native gRPC. Default: not
         * served.
         *
         * @param grpcWeb the gRPC-Web configuration
         * @return this builder
         */
        @NonNull
        public Builder grpcWeb(@NonNull final PbjGrpcWebConfig grpcWeb) {
            this.grpcWeb = requireNonNull(grpcWeb, "grpcWeb");
            return this;
        }

        /**
         * Build the listener.
         *
         * @return the listener
         * @throws IllegalStateException if no address was set
         * @throws IllegalArgumentException if two services share a method path
         */
        @NonNull
        public PbjListener build() {
            if (address == null) {
                throw new IllegalStateException("listener '" + name + "' has no bind address");
            }
            return new PbjListener(this);
        }
    }
}
