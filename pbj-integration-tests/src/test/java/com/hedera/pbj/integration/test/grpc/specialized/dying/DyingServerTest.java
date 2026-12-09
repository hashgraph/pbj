// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc.specialized.dying;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.GrpcTestUtils.ClientTransport;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.integration.test.grpc.GrpcServerGreeterHandle;
import com.hedera.pbj.integration.test.grpc.specialized.SeparateJVMRunner;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import pbj.integration.tests.pbj.integration.tests.GreeterInterface;
import pbj.integration.tests.pbj.integration.tests.HelloReply;
import pbj.integration.tests.pbj.integration.tests.HelloRequest;

@ParameterizedClass(name = "{0} server, {1} client")
@MethodSource("testClassArguments")
public class DyingServerTest {
    private final Class<? extends GrpcServerGreeterHandle> serverClass;
    private final ClientTransport clientTransport;

    public DyingServerTest(Class<? extends GrpcServerGreeterHandle> serverClass, ClientTransport clientTransport) {
        this.serverClass = serverClass;
        this.clientTransport = clientTransport;
    }

    static Stream<Arguments> testClassArguments() {
        final List<Named<Class<? extends GrpcServerGreeterHandle>>> servers = List.of(
                Named.of("PBJ-Helidon", PbjGrpcServerGreeterClientStreamingHandle.class),
                Named.of("PBJ-Netty", NettyPbjGrpcServerGreeterClientStreamingHandle.class),
                Named.of("Google", GoogleProtobufGrpcServerGreeterClientStreamingHandle.class));
        return servers.stream()
                .flatMap(server -> Stream.of(ClientTransport.values()).map(client -> Arguments.of(server, client)));
    }

    /**
     * Test when a server dies in the middle of client streaming requests, or in its onComplete.
     * @param dieInOnComplete true if server dies in onComplete, false if it dies in the middle
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void testClientStreamingMethodServerDiesInTheMiddle(final boolean dieInOnComplete) {
        try (final PortsAllocator.Port port = GrpcTestUtils.PORTS.acquire();
                final GrpcServerGreeterHandle server =
                        new SeparateJVMRunner(serverClass, port.port(), List.of(Boolean.toString(dieInOnComplete)))) {
            server.start();

            final GrpcClient grpcClient =
                    GrpcTestUtils.createGrpcClient(clientTransport, port.port(), GrpcTestUtils.PROTO_OPTIONS);
            final GreeterInterface.GreeterClient client =
                    new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);

            final List<HelloReply> replies = new CopyOnWriteArrayList<>();
            final List<Throwable> errors = new CopyOnWriteArrayList<>();
            final AtomicBoolean completed = new AtomicBoolean(false);
            final Pipeline<? super HelloRequest> requests = client.sayHelloStreamRequest(new Pipeline<>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    // no-op
                }

                @Override
                public void onError(Throwable throwable) {
                    errors.add(throwable);
                }

                @Override
                public void onComplete() {
                    completed.set(true);
                }

                @Override
                public void onNext(HelloReply item) throws RuntimeException {
                    replies.add(item);
                }
            });

            requests.onNext(HelloRequest.newBuilder().name("test name 1").build());
            requests.onNext(HelloRequest.newBuilder().name("test name 2").build());
            if (!dieInOnComplete) { // == die in the middle then
                // Here we kill the server process:
                server.stopNow();
                final HelloRequest request3 =
                        HelloRequest.newBuilder().name("test name 3").build();
                switch (clientTransport) {
                    // The Helidon client fails a send on its dead connection
                    case HELIDON -> assertThrows(UncheckedIOException.class, () -> requests.onNext(request3));
                    // The Netty client never fails a send: it drops sends once the call failed, and reports the
                    // failure only through the reply pipeline
                    case NETTY -> assertDoesNotThrow(() -> requests.onNext(request3));
                }
            } else {
                requests.onNext(HelloRequest.newBuilder().name("test name 3").build());
                requests.onComplete();
            }

            GrpcTestUtils.sleep(grpcClient);

            assertEquals(List.of(), replies);

            assertEquals(1, errors.size());
            // A lost connection is reported as UNAVAILABLE, with the I/O failure as the cause.
            final GrpcException error = assertInstanceOf(GrpcException.class, errors.get(0));
            assertEquals(GrpcStatus.UNAVAILABLE, error.status());
            switch (clientTransport) {
                case HELIDON -> assertInstanceOf(UncheckedIOException.class, error.getCause());
                case NETTY -> assertInstanceOf(IOException.class, error.getCause());
            }

            assertFalse(completed.get());
            grpcClient.close();
        }
    }
}
