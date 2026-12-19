// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.helidon.PbjGrpcServiceConfig;
import com.hedera.pbj.grpc.helidon.PbjRouting;
import com.hedera.pbj.grpc.helidon.config.PbjConfig;
import com.hedera.pbj.grpc.netty.PbjListener;
import com.hedera.pbj.grpc.netty.PbjNettyServer;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import io.helidon.webserver.WebServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** The PBJ GRPC server implementations, for tests that serve a service other than the Greeter. */
public enum PbjServerTransport {
    /** The PBJ GRPC server on Helidon's HTTP/2 web server. */
    HELIDON,
    /** The PBJ GRPC server on Netty. */
    NETTY;

    /**
     * Start a server with one service.
     *
     * @param port the port to bind
     * @param service the service
     * @param encoding the reply encoding
     * @param acceptEncodings the request encodings the service accepts
     * @param maxMessageSize the largest request message
     * @return closes the server
     */
    public AutoCloseable start(
            final int port,
            final ServiceInterface service,
            final String encoding,
            final Set<String> acceptEncodings,
            final int maxMessageSize) {
        return switch (this) {
            case HELIDON -> {
                final PbjConfig pbjConfig = PbjConfig.builder()
                        .name("pbj")
                        .maxMessageSizeBytes(maxMessageSize)
                        .build();
                final WebServer server = WebServer.builder()
                        .port(port)
                        .addProtocol(pbjConfig)
                        .addRouting(PbjRouting.builder()
                                .service(service, new PbjGrpcServiceConfig(encoding, acceptEncodings)))
                        .maxPayloadSize(maxMessageSize)
                        .build()
                        .start();
                yield server::stop;
            }
            case NETTY -> {
                final PbjNettyServer server = PbjNettyServer.builder()
                        .listener(PbjListener.builder("pbj")
                                .bind(new InetSocketAddress(port))
                                .maxMessageSizeBytes(maxMessageSize)
                                .service(
                                        service,
                                        new GrpcServiceOptions(
                                                encoding, acceptEncodings, maxMessageSize, Map.of(), null))
                                .build())
                        .build();
                server.start();
                yield () -> server.stop(Duration.ofSeconds(1));
            }
        };
    }
}
