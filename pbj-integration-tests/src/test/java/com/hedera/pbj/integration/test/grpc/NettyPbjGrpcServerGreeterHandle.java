// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.PbjListener;
import com.hedera.pbj.grpc.netty.PbjNettyServer;
import java.net.InetSocketAddress;
import java.time.Duration;

/** A Greeter handle for the PBJ GRPC server on Netty. */
public class NettyPbjGrpcServerGreeterHandle extends GrpcServerGreeterHandle {
    /** How long {@link #stop()} lets open calls finish before it closes their connections. */
    private static final Duration STOP_GRACE = Duration.ofSeconds(1);

    private final int port;
    private final GrpcServiceOptions serviceOptions;

    private PbjNettyServer server;

    public NettyPbjGrpcServerGreeterHandle(final int port) {
        this(port, GrpcServiceOptions.DEFAULT);
    }

    /**
     * Create a handle that serves the Greeter with its own options, such as a reply encoding.
     *
     * @param port the port to bind
     * @param serviceOptions the service's options
     */
    public NettyPbjGrpcServerGreeterHandle(final int port, final GrpcServiceOptions serviceOptions) {
        this.port = port;
        this.serviceOptions = serviceOptions;
    }

    @Override
    public synchronized void start() {
        if (server != null) {
            throw new IllegalStateException("Server already started");
        }
        final PbjListener listener = PbjListener.builder("greeter")
                .bind(new InetSocketAddress(port))
                .service(this, serviceOptions)
                .build();
        server = PbjNettyServer.builder().listener(listener).build();
        server.start();
    }

    @Override
    public synchronized void stop() {
        stop(STOP_GRACE);
    }

    @Override
    public synchronized void stopNow() {
        stop(Duration.ZERO);
    }

    private void stop(final Duration grace) {
        if (server != null) {
            server.stop(grace);
            server = null;
        }
    }
}
