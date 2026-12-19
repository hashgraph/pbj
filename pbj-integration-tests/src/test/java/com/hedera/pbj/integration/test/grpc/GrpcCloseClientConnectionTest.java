// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.GrpcTestUtils.ClientTransport;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pbj.integration.tests.pbj.integration.tests.GreeterInterface;
import pbj.integration.tests.pbj.integration.tests.HelloReply;
import pbj.integration.tests.pbj.integration.tests.HelloRequest;

/** Test the Pipeline.closeConnection(). */
@ParameterizedClass(name = "{0} server, {1} client")
@MethodSource("testClassArguments")
public class GrpcCloseClientConnectionTest {
    /** How long to wait for a call's replies or error. They arrive long before this unless something is broken. */
    private static final long CALL_END_TIMEOUT_SECONDS = 10;

    private final Function<Integer, GrpcServerGreeterHandle> serverFactory;
    private final ClientTransport clientTransport;

    static Stream<Arguments> testClassArguments() {
        // Pipeline.closeConnection() is a PBJ server feature, so the Google server is not part of the matrix.
        final List<Named<Function<Integer, GrpcServerGreeterHandle>>> servers = List.of(
                Named.of("PBJ-Helidon", PbjGrpcServerGreeterHandle::new),
                Named.of("PBJ-Netty", NettyPbjGrpcServerGreeterHandle::new));
        return servers.stream()
                .flatMap(server -> Stream.of(ClientTransport.values()).map(client -> Arguments.of(server, client)));
    }

    public GrpcCloseClientConnectionTest(
            final Function<Integer, GrpcServerGreeterHandle> serverFactory, final ClientTransport clientTransport) {
        this.serverFactory = serverFactory;
        this.clientTransport = clientTransport;
    }

    /** The bidi method: replies to each request, and closes the connection on "kill me". */
    private static Pipeline<? super HelloRequest> sayHelloStreamBidi(final Pipeline<? super HelloReply> replies) {
        return new Pipeline<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE); // turn off flow control
            }

            @Override
            public void onNext(HelloRequest item) {
                if ("kill me".equals(item.name())) {
                    replies.closeConnection();
                    return;
                }
                final HelloReply reply =
                        HelloReply.newBuilder().message("Hello " + item.name()).build();
                replies.onNext(reply);
            }

            @Override
            public void onError(Throwable throwable) {
                replies.onError(throwable);
            }

            @Override
            public void onComplete() {
                replies.onComplete();
            }
        };
    }

    /**
     * Records what a call receives. The generated bidi client calls onComplete() itself when the application completes
     * its requests, so only replies and errors come from the server.
     */
    private static final class RecordingReplies implements Pipeline<HelloReply> {
        final List<HelloReply> replies = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final AtomicBoolean completed = new AtomicBoolean(false);
        final CountDownLatch errored = new CountDownLatch(1);
        final Semaphore received = new Semaphore(0);

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            // no-op
        }

        @Override
        public void onError(Throwable throwable) {
            errors.add(throwable);
            errored.countDown();
        }

        @Override
        public void onComplete() {
            completed.set(true);
        }

        @Override
        public void onNext(HelloReply item) throws RuntimeException {
            replies.add(item);
            received.release();
        }

        void awaitError() throws InterruptedException {
            assertTrue(errored.await(CALL_END_TIMEOUT_SECONDS, TimeUnit.SECONDS), "The call did not fail");
        }

        void awaitReplies(final int count) throws InterruptedException {
            assertTrue(
                    received.tryAcquire(count, CALL_END_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                    "Expected " + count + " replies, but got " + replies + " and errors " + errors);
        }
    }

    /** Call the bidi method with the names, completing the requests. */
    private static RecordingReplies call(final GreeterInterface.GreeterClient client, final String... names) {
        final RecordingReplies recorder = new RecordingReplies();
        final Pipeline<? super HelloRequest> requests = client.sayHelloStreamBidi(recorder);
        try {
            for (final String name : names) {
                requests.onNext(HelloRequest.newBuilder().name(name).build());
            }
            requests.onComplete();
        } catch (final UncheckedIOException e) {
            // The Helidon client fails sends once the server closed the connection. Only a connection the server
            // closes on "kill me" may do that.
            if (!List.of(names).contains("kill me")) {
                throw e;
            }
        }
        return recorder;
    }

    private static void assertHappyCall(final GreeterInterface.GreeterClient client) throws InterruptedException {
        final RecordingReplies call = call(client, "test name 1", "test name 2", "test name 3");
        call.awaitReplies(3);
        assertEquals(
                List.of(
                        HelloReply.newBuilder().message("Hello test name 1").build(),
                        HelloReply.newBuilder().message("Hello test name 2").build(),
                        HelloReply.newBuilder().message("Hello test name 3").build()),
                call.replies);

        // Log all errors (if any) and assert there's none
        call.errors.forEach(System.err::println);
        assertTrue(call.errors.isEmpty());

        assertTrue(call.completed.get());
    }

    private static void assertNextCallFails(final GreeterInterface.GreeterClient client) throws InterruptedException {
        final RecordingReplies call = new RecordingReplies();
        try {
            final Pipeline<? super HelloRequest> requests = client.sayHelloStreamBidi(call);
            requests.onNext(HelloRequest.newBuilder().name("test name 1").build());
            requests.onComplete();
        } catch (final UncheckedIOException expected) {
            return;
        }
        call.awaitError();
        assertEquals(List.of(), call.replies);
    }

    @Test
    public void testCloseClientConnection() throws InterruptedException {
        try (final PortsAllocator.Port port = GrpcTestUtils.PORTS.acquire();
                final GrpcServerGreeterHandle server = serverFactory.apply(port.port())) {
            server.setSayHelloStreamBidi(GrpcCloseClientConnectionTest::sayHelloStreamBidi);
            server.start();

            try (final GrpcClient grpcClient =
                    GrpcTestUtils.createGrpcClient(clientTransport, port.port(), GrpcTestUtils.PROTO_OPTIONS)) {
                final GreeterInterface.GreeterClient client =
                        new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);

                // The test method isn't blocking (because it returns a requests pipeline), so we wait for the call
                // to fail: the server closing the connection fails it.
                final RecordingReplies call = call(client, "test name 1", "test name 2", "kill me", "test name 3");
                call.awaitError();

                // Server and client run asynchronously. Depending on how fast the closing of the connection happens,
                // the client may not even receive the very first two replies. So we cannot check the list for
                // equality. Instead, we do this:
                assertTrue(call.replies.size() <= 2);
                assertFalse(call.replies.contains(
                        HelloReply.newBuilder().message("Hello kill me").build()));
                assertFalse(call.replies.contains(
                        HelloReply.newBuilder().message("Hello test name 3").build()));

                // A lost connection fails the call with UNAVAILABLE.
                assertEquals(1, call.errors.size(), "Expected 1 error, but got: " + call.errors);
                final GrpcException error = assertInstanceOf(GrpcException.class, call.errors.getFirst());
                assertEquals(GrpcStatus.UNAVAILABLE, error.status());

                switch (clientTransport) {
                    // The Helidon client connects once and never reconnects (spec section 8), so the next call on the
                    // closed connection fails: when it is created if the client already saw the connection close,
                    // otherwise through its reply pipeline.
                    case HELIDON -> assertNextCallFails(client);
                    // The Netty client opens a new connection for the next call after its connection closed (spec
                    // section 8), so the same client keeps working:
                    case NETTY -> assertHappyCall(client);
                }
            }

            // Also ensure that the server is still running and can accept a new connection via a new GrpcClient:
            try (final GrpcClient grpcClient =
                    GrpcTestUtils.createGrpcClient(clientTransport, port.port(), GrpcTestUtils.PROTO_OPTIONS)) {
                assertHappyCall(new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS));
            }
        }
    }
}
