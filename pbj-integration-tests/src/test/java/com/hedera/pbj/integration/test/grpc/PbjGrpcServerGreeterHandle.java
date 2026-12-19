// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import com.hedera.pbj.grpc.helidon.PbjGrpcServiceConfig;
import com.hedera.pbj.grpc.helidon.PbjRouting;
import io.helidon.webserver.WebServer;

/** A Greeter handle for the PBJ GRPC server implementation. */
public class PbjGrpcServerGreeterHandle extends GrpcServerGreeterHandle {
    private final int port;
    private final PbjGrpcServiceConfig serviceConfig;

    private WebServer server;

    public PbjGrpcServerGreeterHandle(final int port) {
        this(port, null);
    }

    /**
     * Create a handle that serves the Greeter with its own config, such as a reply encoding.
     *
     * @param port the port to bind
     * @param serviceConfig the service's config, or null for the default
     */
    public PbjGrpcServerGreeterHandle(final int port, final PbjGrpcServiceConfig serviceConfig) {
        this.port = port;
        this.serviceConfig = serviceConfig;
    }

    @Override
    public synchronized void start() {
        if (server != null) {
            throw new IllegalStateException("Server already started");
        }
        server = WebServer.builder()
                .port(port)
                .addRouting(
                        serviceConfig == null
                                ? PbjRouting.builder().service(this)
                                : PbjRouting.builder().service(this, serviceConfig))
                .maxPayloadSize(10000)
                .build()
                .start();
    }

    @Override
    public synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    @Override
    public void stopNow() {
        // In Helidon, stop() actually closes the server socket on the spot.
        // However, there's no way to abruptly kill open connections, other than by throwing exceptions maybe.
        // We do have tests that throw exceptions on the server thread, so I think we cover those cases.
        // We also have tests that run the server in a separate JVM and kill the process, so we do cover all the cases.
        stop();
    }
}
