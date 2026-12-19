// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.grpc.client.helidon.PbjGrpcClient;
import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.GrpcTestUtils.ClientTransport;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pbj.integration.tests.pbj.integration.tests.TCPIPInfoProviderInterface;
import pbj.integration.tests.pbj.integration.tests.TCPIPReply;
import pbj.integration.tests.pbj.integration.tests.TCPIPRequest;

@ParameterizedClass(name = "PBJ-{0} server, {1} client")
@MethodSource("testClassArguments")
public class TCPIPInfoProviderTest {
    private static final String TEST_NAME = "TCPIPInfoProviderTest Name";
    private static final int MAX_MESSAGE_SIZE = 20 * 1024 * 1024;

    private final PbjServerTransport serverTransport;
    private final ClientTransport clientTransport;

    private PortsAllocator.Port port;
    private AutoCloseable server;
    private GrpcClient grpcClient;

    public static class TCPIPInfoProviderService implements TCPIPInfoProviderInterface {
        @Override
        public @NonNull TCPIPReply provideTCPIP(
                @NonNull TCPIPRequest request, ServiceInterface.RequestOptions requestOptions) {
            final InetSocketAddress inetSocketAddress = (InetSocketAddress) requestOptions.remoteAddress();
            return TCPIPReply.newBuilder()
                    .name(request.name())
                    .host(inetSocketAddress.getHostString())
                    .port(inetSocketAddress.getPort())
                    .numOfCertificates(requestOptions
                            .remoteCertificateChain()
                            .map(certs -> certs.length)
                            .orElse(-1))
                    .build();
        }
    }

    public TCPIPInfoProviderTest(final PbjServerTransport serverTransport, final ClientTransport clientTransport) {
        this.serverTransport = serverTransport;
        this.clientTransport = clientTransport;
    }

    static Stream<Arguments> testClassArguments() {
        // The Google server is not part of the matrix: this test checks what the PBJ servers hand the service in its
        // RequestOptions.
        return Stream.of(PbjServerTransport.values())
                .flatMap(server -> Stream.of(ClientTransport.values()).map(client -> Arguments.of(server, client)));
    }

    @BeforeEach
    void setup() {
        port = GrpcTestUtils.PORTS.acquire();
        server = serverTransport.start(
                port.port(),
                new TCPIPInfoProviderService(),
                GrpcCompression.IDENTITY,
                Set.of(GrpcCompression.IDENTITY),
                MAX_MESSAGE_SIZE);
        grpcClient = GrpcTestUtils.createGrpcClient(
                clientTransport,
                port.port(),
                GrpcTestUtils.PROTO_OPTIONS,
                GrpcCompression.IDENTITY,
                Set.of(GrpcCompression.IDENTITY),
                Codec.DEFAULT_MAX_SIZE,
                Codec.DEFAULT_MAX_SIZE * 5);
    }

    @AfterEach
    void teardown() throws Exception {
        grpcClient.close();
        server.close();
        port.close();
    }

    @Test
    void testTCPIPInfoProvider() {
        TCPIPInfoProviderInterface.TCPIPInfoProviderClient client =
                new TCPIPInfoProviderInterface.TCPIPInfoProviderClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);

        final TCPIPReply reply =
                client.provideTCPIP(TCPIPRequest.newBuilder().name(TEST_NAME).build());

        assertEquals(TEST_NAME, reply.name());
        assertEquals("127.0.0.1", reply.host());

        if (grpcClient instanceof PbjGrpcClient pbjGrpcClient) {
            InetSocketAddress localAddress = (InetSocketAddress) pbjGrpcClient.getLocalAddress();
            assertEquals(localAddress.getPort(), reply.port());
        } else {
            // The Netty client does not expose its local address. Its calls share one connection, so a second call
            // must come from the same client port, which is not the server's.
            assertNotEquals(port.port(), reply.port());
            assertTrue(reply.port() > 0);
            assertEquals(
                    reply.port(),
                    client.provideTCPIP(
                                    TCPIPRequest.newBuilder().name(TEST_NAME).build())
                            .port());
        }

        assertEquals(-1, reply.numOfCertificates());
    }
}
