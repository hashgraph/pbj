// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.jmh.grpc;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.helidon.PbjGrpcServiceConfig;
import com.hedera.pbj.grpc.helidon.PbjRouting;
import com.hedera.pbj.grpc.helidon.config.PbjConfig;
import com.hedera.pbj.grpc.netty.PbjListener;
import com.hedera.pbj.grpc.netty.PbjNettyServer;
import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import io.helidon.webserver.WebServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import pbj.integration.tests.pbj.integration.tests.GreeterInterface;
import pbj.integration.tests.pbj.integration.tests.HelloReply;
import pbj.integration.tests.pbj.integration.tests.HelloRequest;

/**
 * A benchmark for PBJ GRPC Client and Server.
 *
 * Global parameters:
 *  - the warmup and measurement iterations in annotations below
 *  - INVOCATIONS constant at the top of the class below
 * Benchmark state parameters:
 *  - PayloadWeight enum
 *  - encodings (e.g. "gzip", or "gzip,identity")
 *  - streamCount in StreamingState below
 *  - transport: "helidon" runs the Helidon server and client, "netty" the Netty server and client
 * The system property pbj.bench.networkMbps turns on {@link NetworkLatencySimulator} (Helidon only; off by default).
 */
@SuppressWarnings("unused")
@State(Scope.Benchmark)
@Fork(1)
@Warmup(iterations = 1)
@Measurement(iterations = 3)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Mode.Throughput)
public class PbjGrpcBench {
    private static final int INVOCATIONS = 2_000;

    static {
        // Off unless -Dpbj.bench.networkMbps is set; it can only slow down the Helidon client.
        NetworkLatencySimulator.simulateIfConfigured(false);
    }

    /** The transports a benchmark can run on. The server and the client use the same one. */
    public enum Transport {
        /** {@code pbj-grpc-helidon} server and {@code pbj-grpc-client-helidon} client. */
        HELIDON,
        /** {@code pbj-grpc-netty} server and {@code pbj-grpc-client-netty} client. */
        NETTY;

        /**
         * Parse a benchmark parameter value.
         *
         * @param name "helidon" or "netty"
         * @return the transport
         */
        public static Transport of(final String name) {
            final Transport transport = valueOf(name.toUpperCase(Locale.ROOT));
            if (transport == NETTY && NetworkLatencySimulator.isEnabled()) {
                throw new IllegalStateException("The network latency simulator only slows down the Helidon client; "
                        + "unset -D" + NetworkLatencySimulator.SPEED_PROPERTY + " to compare transports");
            }
            return transport;
        }

        /**
         * Get the client transport of the same name.
         *
         * @return the client transport
         */
        public GrpcTestUtils.ClientTransport client() {
            return this == HELIDON ? GrpcTestUtils.ClientTransport.HELIDON : GrpcTestUtils.ClientTransport.NETTY;
        }
    }

    /** A running server, stopped by {@link #close()}. */
    public record ServerHandle(AutoCloseable server) implements AutoCloseable {
        /** The largest message the benchmark servers accept. */
        private static final int MAX_PAYLOAD_SIZE = 20 * 1024 * 1024;

        @Override
        public void close() throws Exception {
            server.close();
        }

        /**
         * Start a server for one service.
         *
         * @param transport the server transport
         * @param port the port to bind
         * @param service the service
         * @param encodings the reply encoding first, then any other accepted request encodings
         * @return the running server
         */
        public static ServerHandle start(
                final Transport transport, final int port, final ServiceInterface service, final String[] encodings) {
            final String encoding = encodings[0];
            final Set<String> acceptEncodings = Set.of(encodings);
            return switch (transport) {
                case HELIDON -> {
                    final PbjConfig pbjConfig = PbjConfig.builder()
                            .name("pbj")
                            .maxMessageSizeBytes(MAX_PAYLOAD_SIZE)
                            .build();
                    final WebServer server = WebServer.builder()
                            .port(port)
                            .addProtocol(pbjConfig)
                            .addRouting(PbjRouting.builder()
                                    .service(service, new PbjGrpcServiceConfig(encoding, acceptEncodings)))
                            .maxPayloadSize(MAX_PAYLOAD_SIZE)
                            .build()
                            .start();
                    yield new ServerHandle(server::stop);
                }
                case NETTY -> {
                    final PbjNettyServer server = PbjNettyServer.builder()
                            .listener(PbjListener.builder("pbj")
                                    .bind(new InetSocketAddress(port))
                                    .maxMessageSizeBytes(MAX_PAYLOAD_SIZE)
                                    .service(
                                            service,
                                            new GrpcServiceOptions(
                                                    encoding, acceptEncodings, MAX_PAYLOAD_SIZE, Map.of(), null))
                                    .build())
                            .build();
                    server.start();
                    yield new ServerHandle(() -> server.stop(Duration.ofSeconds(1)));
                }
            };
        }
    }

    static GreeterInterface.GreeterClient createClient(
            final Transport transport, final int port, final String[] encodings) {
        final GrpcClient grpcClient;
        if (encodings == null || encodings.length == 0) {
            grpcClient = GrpcTestUtils.createGrpcClient(transport.client(), port, GrpcTestUtils.PROTO_OPTIONS);
        } else {
            grpcClient = GrpcTestUtils.createGrpcClient(
                    transport.client(),
                    port,
                    GrpcTestUtils.PROTO_OPTIONS,
                    encodings[0],
                    Set.of(encodings),
                    Codec.DEFAULT_MAX_SIZE,
                    Codec.DEFAULT_MAX_SIZE * 5);
        }

        return new GreeterInterface.GreeterClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);
    }

    @State(Scope.Thread)
    public static class UnaryState {
        @Param
        PayloadWeight weight;

        @Param({"identity", "gzip", "zstd"})
        String encodings;

        @Param({"helidon", "netty"})
        String transport;

        PortsAllocator.Port port;
        ServerHandle server;
        GreeterInterface.GreeterClient client;

        void setup(int streamCount) {
            final String[] splitEncodings = encodings.split(",");
            final Transport serverTransport = Transport.of(transport);
            port = GrpcTestUtils.PORTS.acquire();
            server = ServerHandle.start(
                    serverTransport, port.port(), new GreeterService(weight, streamCount), splitEncodings);
            client = createClient(serverTransport, port.port(), splitEncodings);
        }

        @Setup(Level.Trial)
        public void setup() {
            setup(1);
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            try {
                client.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            client = null;
            try {
                server.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            server = null;
            try {
                port.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            port = null;
        }
    }

    // There's code duplicated from UnaryState above. It's because JMH is having troubles when states use inheritance.
    @State(Scope.Thread)
    public static class StreamingState {
        // Skip the SUPER weight as it would be too slow.
        @Param({"LIGHT", "NORMAL", "HEAVY"})
        PayloadWeight weight;

        // Streaming benchmarks are much slower than unary. Also, compression benchmarks are much slower than identity.
        // So for streaming, only test the identity:
        @Param({"identity"})
        String encodings;

        @Param({"1", "10"})
        int streamCount;

        @Param({"helidon", "netty"})
        String transport;

        PortsAllocator.Port port;
        ServerHandle server;
        GreeterInterface.GreeterClient client;

        void setup(int streamCount) {
            final String[] splitEncodings = encodings.split(",");
            final Transport serverTransport = Transport.of(transport);
            port = GrpcTestUtils.PORTS.acquire();
            server = ServerHandle.start(
                    serverTransport, port.port(), new GreeterService(weight, streamCount), splitEncodings);
            client = createClient(serverTransport, port.port(), splitEncodings);
        }

        @Setup(Level.Trial)
        public void setup() {
            setup(streamCount);
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            try {
                client.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            client = null;
            try {
                server.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            server = null;
            try {
                port.close();
            } catch (Exception ex) {
                ex.printStackTrace();
            }
            port = null;
        }
    }

    @Benchmark
    @OperationsPerInvocation(INVOCATIONS)
    public void benchUnary(final UnaryState state, final Blackhole blackhole) {
        try {
            for (int i = 1; i <= INVOCATIONS; i++) {
                blackhole.consume(state.client.sayHello(state.weight.requestSupplier.get()));
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    @Benchmark
    @OperationsPerInvocation(INVOCATIONS)
    public void benchServerStreaming(final StreamingState state, final Blackhole blackhole) {
        try {
            for (int i = 1; i <= INVOCATIONS; i++) {
                final CountDownLatch latch = new CountDownLatch(1);
                state.client.sayHelloStreamReply(state.weight.requestSupplier.get(), new Pipeline<>() {
                    @Override
                    public void onNext(HelloReply item) throws RuntimeException {
                        blackhole.consume(item);
                    }

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {}

                    @Override
                    public void onError(Throwable throwable) {
                        new RuntimeException(throwable).printStackTrace();
                    }

                    @Override
                    public void onComplete() {
                        latch.countDown();
                    }
                });
                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    @Benchmark
    @OperationsPerInvocation(INVOCATIONS)
    public void benchClientStreaming(final StreamingState state, final Blackhole blackhole) {
        try {
            for (int i = 1; i <= INVOCATIONS; i++) {
                final CountDownLatch latch = new CountDownLatch(1);
                final Pipeline<? super HelloRequest> requests = state.client.sayHelloStreamRequest(new Pipeline<>() {
                    @Override
                    public void onNext(HelloReply item) throws RuntimeException {
                        blackhole.consume(item);
                    }

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(state.streamCount);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        new RuntimeException(throwable).printStackTrace();
                    }

                    @Override
                    public void onComplete() {
                        latch.countDown();
                    }
                });
                for (int j = 0; j < state.streamCount; j++) {
                    requests.onNext(state.weight.requestSupplier.get());
                }

                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    @Benchmark
    @OperationsPerInvocation(INVOCATIONS)
    public void benchBidiStreaming(final StreamingState state, final Blackhole blackhole) {
        try {
            for (int i = 1; i <= INVOCATIONS; i++) {
                final CountDownLatch latch = new CountDownLatch(1);
                final Pipeline<? super HelloRequest> requests = state.client.sayHelloStreamBidi(new Pipeline<>() {
                    @Override
                    public void onNext(HelloReply item) throws RuntimeException {
                        blackhole.consume(item);
                    }

                    @Override
                    public void onSubscribe(Flow.Subscription subscription) {
                        subscription.request(state.streamCount);
                    }

                    @Override
                    public void onError(Throwable throwable) {
                        new RuntimeException(throwable).printStackTrace();
                    }

                    @Override
                    public void onComplete() {
                        latch.countDown();
                    }
                });
                for (int j = 0; j < state.streamCount; j++) {
                    requests.onNext(state.weight.requestSupplier.get());
                }

                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    public static void main(String[] args) throws Exception {
        Options opt =
                new OptionsBuilder().include(PbjGrpcBench.class.getSimpleName()).build();

        new Runner(opt).run();
    }
}
