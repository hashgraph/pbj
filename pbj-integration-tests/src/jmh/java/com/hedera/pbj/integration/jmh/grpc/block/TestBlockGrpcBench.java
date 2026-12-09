// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.jmh.grpc.block;

import com.hedera.pbj.grpc.common.compression.ZstdGrpcTransformer;
import com.hedera.pbj.integration.grpc.GrpcTestUtils;
import com.hedera.pbj.integration.grpc.PortsAllocator;
import com.hedera.pbj.integration.jmh.grpc.NetworkLatencySimulator;
import com.hedera.pbj.integration.jmh.grpc.PbjGrpcBench;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import java.io.IOException;
import java.io.UncheckedIOException;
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
import pbj.integration.tests.pbj.integration.tests.TestBlock;
import pbj.integration.tests.pbj.integration.tests.TestBlockRequest;
import pbj.integration.tests.pbj.integration.tests.TestBlockStreamerInterface;

/**
 * A benchmark for PBJ GRPC Client and Server, streaming test blocks.
 *
 * Global parameters:
 *  - the warmup and measurement iterations in annotations below
 *  - INVOCATIONS constant at the top of the class below
 *  - the system property pbj.bench.networkMbps, see {@link NetworkLatencySimulator} (off by default)
 * Benchmark state parameters:
 *  - maxBlockSize: the largest test block, in bytes
 *  - encodings (e.g. "gzip", or "gzip,identity")
 *  - transport: "helidon" runs the Helidon server and client, "netty" the Netty server and client
 */
@SuppressWarnings("unused")
@State(Scope.Benchmark)
@Fork(1)
@Warmup(iterations = 1)
@Measurement(iterations = 3)
@OutputTimeUnit(TimeUnit.SECONDS)
@BenchmarkMode(Mode.Throughput)
public class TestBlockGrpcBench {
    private static final int INVOCATIONS = 400;

    static {
        new ZstdGrpcTransformer(-5).register("zstd-5");
        // new ZstdGrpcTransformer(3).register("zstd"); // supported by PBJ by default
        new ZstdGrpcTransformer(10).register("zstd10");

        // Off unless -Dpbj.bench.networkMbps is set; it can only slow down the Helidon client.
        NetworkLatencySimulator.simulateIfConfigured(true);
    }

    static TestBlockStreamerInterface.TestBlockStreamerClient createClient(
            final PbjGrpcBench.Transport transport, final int port, final String[] encodings) {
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

        return new TestBlockStreamerInterface.TestBlockStreamerClient(grpcClient, GrpcTestUtils.PROTO_OPTIONS);
    }

    @State(Scope.Thread)
    public static class BenchState {
        @Param({"102400", "524288", "2048000"})
        int maxBlockSize;

        @Param({"identity", "gzip", "zstd", "zstd10", "zstd-5"})
        String encodings;

        @Param({"helidon", "netty"})
        String transport;

        PortsAllocator.Port port;
        PbjGrpcBench.ServerHandle server;
        TestBlockStreamerInterface.TestBlockStreamerClient client;

        @Setup(Level.Trial)
        public void setup() {
            final String[] splitEncodings = encodings.split(",");
            final PbjGrpcBench.Transport serverTransport = PbjGrpcBench.Transport.of(transport);
            port = GrpcTestUtils.PORTS.acquire();
            server = PbjGrpcBench.ServerHandle.start(
                    serverTransport, port.port(), new TestBlockStreamerService(maxBlockSize), splitEncodings);
            client = createClient(serverTransport, port.port(), splitEncodings);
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
    public void benchUnary(final BenchState state, final Blackhole blackhole) {
        try {
            for (int i = 1; i <= INVOCATIONS; i++) {
                blackhole.consume(state.client.getBlock(
                        TestBlockRequest.newBuilder().num(i).build()));
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    @Benchmark
    @OperationsPerInvocation(INVOCATIONS)
    public void benchBidiStreaming(final BenchState state, final Blackhole blackhole) {
        try {
            final CountDownLatch latch = new CountDownLatch(INVOCATIONS);
            final Pipeline<? super TestBlockRequest> requests = state.client.streamBlocks(new Pipeline<>() {
                @Override
                public void onNext(TestBlock item) throws RuntimeException {
                    blackhole.consume(item);
                    latch.countDown();
                }

                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                    subscription.request(INVOCATIONS);
                }

                @Override
                public void onError(Throwable throwable) {
                    latch.countDown();
                    if (throwable instanceof UncheckedIOException uioe
                            && uioe.getCause() instanceof IOException ioe
                            && ioe.getMessage() != null
                            // We create this message in PbjGrpcCall. It's not localized. So the check is good:
                            && ioe.getMessage().contains("sendPing failed")) {
                        // A streaming server may close its connection sometimes before
                        // the client has received and processed all the replies. However, the client's
                        // PbjGrpcCall may try and ping the server during the processing. This results in
                        // calling this method. And this seems to happen often enough to print this error
                        // more often than we'd like. So we just ignore this particular error altogether here.
                        return;
                    }
                    if (throwable instanceof GrpcException grpcException
                            && grpcException.status() == GrpcStatus.CANCELLED) {
                        // The bidi calls are never completed, so closing the client at the end of a trial cancels
                        // them. That is expected, not a failure. This also hides a CANCELLED in the middle of a
                        // run, which a benchmark can live with: the cancelled invocation still counts down.
                        return;
                    }
                    new RuntimeException(throwable).printStackTrace();
                }

                @Override
                public void onComplete() {}
            });
            requests.onNext(TestBlockRequest.newBuilder().num(INVOCATIONS).build());
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } catch (Exception e) {
            // Keep running because network may fail sometimes.
            e.printStackTrace();
        }
    }

    public static void main(String[] args) throws Exception {
        Options opt = new OptionsBuilder()
                .include(TestBlockGrpcBench.class.getSimpleName())
                .build();

        new Runner(opt).run();
    }
}
