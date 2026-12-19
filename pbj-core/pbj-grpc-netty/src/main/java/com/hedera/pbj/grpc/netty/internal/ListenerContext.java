// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.PbjListener;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import java.time.Duration;
import java.util.concurrent.Executor;

/**
 * Everything a connection on one running listener needs: its configuration, its routes, and the server's shared
 * resources. Created by the server when it starts.
 *
 * @param listener the listener configuration
 * @param router the gRPC routes of the listener's services
 * @param httpRoutes the listener's plain HTTP routes
 * @param callbackExecutor the executor for application callbacks of services without their own executor:
 *     {@link GrpcServiceOptions#DIRECT_EXECUTOR} for direct mode, otherwise an executor to serialize each stream's
 *     callbacks onto
 * @param routeExecutor where plain HTTP route handlers run; never an event loop, as handlers may block
 * @param metrics the server's metrics listener
 * @param allocator the server's buffer allocator
 * @param tls the TLS setup of a TLS listener, or null for plaintext
 * @param grpcWeb the listener's gRPC-Web state, or null if it does not serve gRPC-Web
 */
public record ListenerContext(
        @NonNull PbjListener listener,
        @NonNull GrpcRouter router,
        @NonNull HttpRouteTable httpRoutes,
        @NonNull Executor callbackExecutor,
        @NonNull Executor routeExecutor,
        @NonNull GrpcMetrics metrics,
        @NonNull ByteBufAllocator allocator,
        @Nullable Tls tls,
        @Nullable GrpcWebContext grpcWeb) {
    /**
     * The TLS setup of a listener.
     *
     * @param sslContext creates each connection's TLS engine
     * @param handshakeTimeout how long a handshake may take before the connection is closed
     */
    public record Tls(
            @NonNull SslContext sslContext, @NonNull Duration handshakeTimeout) {
        /** Validates the arguments. */
        public Tls {
            requireNonNull(sslContext, "sslContext");
            requireNonNull(handshakeTimeout, "handshakeTimeout");
        }
    }

    /** Validates the arguments. */
    public ListenerContext {
        requireNonNull(listener, "listener");
        requireNonNull(router, "router");
        requireNonNull(httpRoutes, "httpRoutes");
        requireNonNull(callbackExecutor, "callbackExecutor");
        requireNonNull(routeExecutor, "routeExecutor");
        requireNonNull(metrics, "metrics");
        requireNonNull(allocator, "allocator");
    }

    /**
     * Create a context whose gRPC-Web state, with a new admission counter, comes from the listener's configuration.
     *
     * @param listener the listener configuration
     * @param router the gRPC routes of the listener's services
     * @param httpRoutes the listener's plain HTTP routes
     * @param callbackExecutor the executor for application callbacks of services without their own executor
     * @param routeExecutor where plain HTTP route handlers run
     * @param metrics the server's metrics listener
     * @param allocator the server's buffer allocator
     * @param tls the TLS setup of a TLS listener, or null for plaintext
     */
    public ListenerContext(
            @NonNull final PbjListener listener,
            @NonNull final GrpcRouter router,
            @NonNull final HttpRouteTable httpRoutes,
            @NonNull final Executor callbackExecutor,
            @NonNull final Executor routeExecutor,
            @NonNull final GrpcMetrics metrics,
            @NonNull final ByteBufAllocator allocator,
            @Nullable final Tls tls) {
        this(
                listener,
                router,
                httpRoutes,
                callbackExecutor,
                routeExecutor,
                metrics,
                allocator,
                tls,
                GrpcWebContext.of(listener.grpcWeb()));
    }

    /**
     * Get the executor for a route's application callbacks: the service's own executor if it set one, otherwise
     * {@link #callbackExecutor()}.
     *
     * @param route the route
     * @return the executor; {@link GrpcServiceOptions#DIRECT_EXECUTOR} means run on the event loop
     */
    @NonNull
    public Executor executorFor(@NonNull final GrpcRouter.Route route) {
        final Executor serviceExecutor = route.options().executor();
        return serviceExecutor != null ? serviceExecutor : callbackExecutor;
    }
}
