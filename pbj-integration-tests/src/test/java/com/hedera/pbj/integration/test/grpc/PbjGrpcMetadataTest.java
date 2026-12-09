// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.GrpcTestUtils.ClientTransport;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pbj.integration.tests.pbj.integration.tests.GreeterInterface;
import pbj.integration.tests.pbj.integration.tests.HelloReply;
import pbj.integration.tests.pbj.integration.tests.HelloRequest;

@ParameterizedClass(name = "PBJ-{0} server, {1} client")
@MethodSource("testClassArguments")
public class PbjGrpcMetadataTest {
    private static final String DATA_NAME = "test-greeter-metadata-header-name";
    private static final int MAX_MESSAGE_SIZE = 20 * 1024 * 1024;

    private final PbjServerTransport serverTransport;
    private final ClientTransport clientTransport;

    private PortsAllocator.Port port;
    private AutoCloseable server;
    private GrpcClient grpcClient;

    record OptionsWithMetadata(Optional<String> authority, String contentType, Map<String, String> metadata)
            implements ServiceInterface.RequestOptions {}

    public static class MetadataGreeterService implements GreeterInterface {
        @Override
        public HelloReply sayHello(HelloRequest request, RequestOptions requestOptions) {
            return HelloReply.newBuilder()
                    .message("Hello " + request.name()
                            + (requestOptions.metadata().containsKey(DATA_NAME)
                                    ? (" " + requestOptions.metadata().get(DATA_NAME))
                                    : ""))
                    .build();
        }
    }

    public PbjGrpcMetadataTest(final PbjServerTransport serverTransport, final ClientTransport clientTransport) {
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
                new MetadataGreeterService(),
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
    void testNoMetadata() {
        // Use default options, so there's no any metadata
        GreeterInterface.GreeterClient client =
                new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);

        final HelloReply reply =
                client.sayHello(HelloRequest.newBuilder().name("name").build());

        assertEquals("Hello name", reply.message());
    }

    @Test
    void testWithEmptyMetadata() {
        OptionsWithMetadata options =
                new OptionsWithMetadata(Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC, Map.of());
        GreeterInterface.GreeterClient client = new GreeterInterface.GreeterClient(grpcClient, options);

        final HelloReply reply =
                client.sayHello(HelloRequest.newBuilder().name("name").build());

        assertEquals("Hello name", reply.message());
    }

    @Test
    void testWithRandomMetadata() {
        OptionsWithMetadata options = new OptionsWithMetadata(
                Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC, Map.of("random-header", "data"));
        GreeterInterface.GreeterClient client = new GreeterInterface.GreeterClient(grpcClient, options);

        final HelloReply reply =
                client.sayHello(HelloRequest.newBuilder().name("name").build());

        assertEquals("Hello name", reply.message());
    }

    @Test
    void testWithTestMetadata() {
        OptionsWithMetadata options = new OptionsWithMetadata(
                Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC, Map.of(DATA_NAME, "the data"));
        GreeterInterface.GreeterClient client = new GreeterInterface.GreeterClient(grpcClient, options);

        final HelloReply reply =
                client.sayHello(HelloRequest.newBuilder().name("name").build());

        assertEquals("Hello name the data", reply.message());
    }

    @Test
    void testWithTestMetadataPerRequest() {
        GreeterInterface.GreeterClient client =
                new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);

        OptionsWithMetadata options = new OptionsWithMetadata(
                Optional.empty(),
                ServiceInterface.RequestOptions.APPLICATION_GRPC,
                Map.of(DATA_NAME, "per-request data"));
        final HelloReply reply =
                client.sayHello(HelloRequest.newBuilder().name("name").build(), options);

        assertEquals("Hello name per-request data", reply.message());
    }
}
