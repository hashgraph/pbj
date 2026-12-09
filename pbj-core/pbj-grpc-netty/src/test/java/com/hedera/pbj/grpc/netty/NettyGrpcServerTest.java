// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Headers;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Serves the greeter over native gRPC and checks it with the io.grpc client. */
@Timeout(10)
class NettyGrpcServerTest {
    private static final HelloRequest PBJ =
            HelloRequest.newBuilder().setName("PBJ").build();
    private static final String SAY_HELLO = "/greeter.Greeter/sayHello";

    private final TestServers servers = new TestServers();
    private final RecordingGreeter greeter = new RecordingGreeter();

    @AfterEach
    void tearDown() throws InterruptedException {
        servers.close();
    }

    private GreeterGrpc.GreeterBlockingStub blockingStub(final PbjNettyServer server) {
        return GreeterGrpc.newBlockingStub(servers.channel(server));
    }

    private PbjNettyServer startGreeter() {
        return servers.start(listener -> listener.service(greeter));
    }

    /** The greeter, recording the request options and thread of each call, with replaceable unary behaviour. */
    static class RecordingGreeter extends GreeterServiceImpl {
        final AtomicReference<RequestOptions> lastOptions = new AtomicReference<>();
        final AtomicReference<String> lastThread = new AtomicReference<>();
        volatile java.util.function.Function<HelloRequest, HelloReply> unary;

        @Override
        public HelloReply sayHello(final HelloRequest request) {
            lastThread.set(Thread.currentThread().getName());
            return unary != null ? unary.apply(request) : super.sayHello(request);
        }

        @NonNull
        @Override
        public Pipeline<? super Bytes> open(
                @NonNull final Method method,
                @NonNull final RequestOptions options,
                @NonNull final Pipeline<? super Bytes> replies) {
            lastOptions.set(options);
            return super.open(method, options, replies);
        }
    }

    @Test
    void unary() {
        final PbjNettyServer server = startGreeter();
        assertThat(blockingStub(server).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");
    }

    @Test
    void serverStreaming() {
        final PbjNettyServer server = startGreeter();
        final Iterator<HelloReply> replies = blockingStub(server).sayHelloStreamReply(PBJ);
        final List<String> messages = new ArrayList<>();
        replies.forEachRemaining(reply -> messages.add(reply.getMessage()));
        assertThat(messages).hasSize(10).containsOnly("Hello!");
    }

    @Test
    void clientStreaming() throws Exception {
        final PbjNettyServer server = startGreeter();
        final ReplyCollector collector = new ReplyCollector();
        final StreamObserver<HelloRequest> requests =
                GreeterGrpc.newStub(servers.channel(server)).sayHelloStreamRequest(collector);
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            names.add("n" + i);
            requests.onNext(HelloRequest.newBuilder().setName("n" + i).build());
        }
        requests.onCompleted();
        assertThat(collector.done.get(5, TimeUnit.SECONDS)).isNull();
        assertThat(collector.replies).containsExactly("Hello " + String.join(", ", names));
    }

    @Test
    void bidi() throws Exception {
        final PbjNettyServer server = startGreeter();
        final ReplyCollector collector = new ReplyCollector();
        final StreamObserver<HelloRequest> requests =
                GreeterGrpc.newStub(servers.channel(server)).sayHelloStreamBidi(collector);
        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            expected.add("Hello " + i);
            requests.onNext(
                    HelloRequest.newBuilder().setName(Integer.toString(i)).build());
        }
        requests.onCompleted();
        assertThat(collector.done.get(5, TimeUnit.SECONDS)).isNull();
        assertThat(collector.replies).containsExactlyElementsOf(expected);
    }

    @Test
    void closeConnectionEndsEveryOpenStream() throws Exception {
        // Pipeline.closeConnection() closes the connection with all its streams, including the caller's own.
        final GreeterServiceImpl closingGreeter = new GreeterServiceImpl() {
            @Override
            public Pipeline<? super HelloRequest> sayHelloStreamBidi(final Pipeline<? super HelloReply> replies) {
                final Pipeline<? super HelloRequest> echo = super.sayHelloStreamBidi(replies);
                return new Pipeline<HelloRequest>() {
                    @Override
                    public void onSubscribe(final java.util.concurrent.Flow.Subscription subscription) {
                        echo.onSubscribe(subscription);
                    }

                    @Override
                    public void onNext(final HelloRequest item) {
                        if ("close".equals(item.getName())) {
                            replies.closeConnection();
                        } else {
                            echo.onNext(item);
                        }
                    }

                    @Override
                    public void onError(final Throwable throwable) {
                        echo.onError(throwable);
                    }

                    @Override
                    public void onComplete() {
                        echo.onComplete();
                    }
                };
            }
        };
        final PbjNettyServer server = servers.start(listener -> listener.service(closingGreeter));
        final GreeterGrpc.GreeterStub stub = GreeterGrpc.newStub(servers.channel(server));
        final ReplyCollector other = new ReplyCollector();
        stub.sayHelloStreamBidi(other).onNext(PBJ);
        final ReplyCollector closing = new ReplyCollector();
        final StreamObserver<HelloRequest> requests = stub.sayHelloStreamBidi(closing);
        requests.onNext(PBJ);
        requests.onNext(HelloRequest.newBuilder().setName("close").build());
        requests.onCompleted();

        for (final ReplyCollector call : List.of(closing, other)) {
            assertThatThrownBy(() -> call.done.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(StatusRuntimeException.class)
                    .cause()
                    .satisfies(e -> assertThat(
                                    ((StatusRuntimeException) e).getStatus().getCode())
                            .isEqualTo(Status.Code.UNAVAILABLE));
        }
    }

    @Test
    void unknownMethodIsUnimplemented() {
        final PbjNettyServer server = startGreeter();
        final MethodDescriptor<HelloRequest, HelloReply> missing =
                MethodDescriptor.<HelloRequest, HelloReply>newBuilder()
                        .setType(MethodDescriptor.MethodType.UNARY)
                        .setFullMethodName("greeter.Greeter/missing")
                        .setRequestMarshaller(ProtoUtils.marshaller(HelloRequest.getDefaultInstance()))
                        .setResponseMarshaller(ProtoUtils.marshaller(HelloReply.getDefaultInstance()))
                        .build();
        final ManagedChannel channel = servers.channel(server);
        assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(channel, missing, CallOptions.DEFAULT, PBJ))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
        // The connection is still usable.
        assertThat(GreeterGrpc.newBlockingStub(channel).sayHello(PBJ).getMessage())
                .isEqualTo("Hello PBJ");
    }

    @Test
    void wrongContentTypeIs415() throws Exception {
        final PbjNettyServer server = startGreeter();
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult result =
                    client.headers(1, RawHttp2Client.grpcHeaders(SAY_HELLO, "text/plain"), false);
            client.data(1, RawHttp2Client.grpcFrame(PBJ.toByteArray()), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("415");
        }
    }

    @Test
    void nonPostIsNotFound() throws Exception {
        final PbjNettyServer server = startGreeter();
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final Http2Headers headers = RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc");
            headers.method("GET");
            final RawHttp2Client.StreamResult result = client.headers(1, headers, true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("404");
            assertThat(result.headers.getFirst().get("content-type").toString()).startsWith("text/plain");
        }
    }

    @Test
    void gzipRequestAndResponse() {
        final GrpcServiceOptions gzip = new GrpcServiceOptions(
                "gzip",
                GrpcServiceOptions.DEFAULT.acceptEncodings(),
                GrpcServiceOptions.DEFAULT.maxMessageSizeBytes(),
                java.util.Map.of(),
                null);
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter, gzip));
        final AtomicReference<String> responseEncoding = new AtomicReference<>();
        final Channel channel = ClientInterceptors.intercept(servers.channel(server), new ClientInterceptor() {
            @Override
            public <Q, R> ClientCall<Q, R> interceptCall(
                    final MethodDescriptor<Q, R> method, final CallOptions options, final Channel next) {
                return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, options)) {
                    @Override
                    public void start(final Listener<R> listener, final Metadata headers) {
                        super.start(
                                new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                                    @Override
                                    public void onHeaders(final Metadata responseHeaders) {
                                        responseEncoding.set(responseHeaders.get(
                                                Metadata.Key.of("grpc-encoding", Metadata.ASCII_STRING_MARSHALLER)));
                                        super.onHeaders(responseHeaders);
                                    }
                                },
                                headers);
                    }
                };
            }
        });
        final HelloRequest big =
                HelloRequest.newBuilder().setName("x".repeat(5000)).build();
        final HelloReply reply =
                GreeterGrpc.newBlockingStub(channel).withCompression("gzip").sayHello(big);
        assertThat(reply.getMessage()).isEqualTo("Hello " + "x".repeat(5000));
        assertThat(responseEncoding.get()).isEqualTo("gzip");
    }

    @Test
    void metadataReachesService() {
        final PbjNettyServer server = startGreeter();
        final Metadata metadata = new Metadata();
        metadata.put(Metadata.Key.of("x-user-agent", Metadata.ASCII_STRING_MARSHALLER), "netty-test");
        blockingStub(server)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                .sayHello(PBJ);
        assertThat(greeter.lastOptions.get().metadata()).containsEntry("x-user-agent", "netty-test");
    }

    @Test
    void remoteAddressPresent() {
        final PbjNettyServer server = startGreeter();
        blockingStub(server).sayHello(PBJ);
        assertThat(greeter.lastOptions.get().remoteAddress())
                .isInstanceOfSatisfying(InetSocketAddress.class, address -> assertThat(address.getAddress())
                        .isEqualTo(InetAddress.getLoopbackAddress()));
    }

    @Test
    void deadlineExceeded() throws Exception {
        // A raw client with grpc-timeout and no deadline of its own, so only the server can end the call.
        final RecordingMetrics metrics = new RecordingMetrics();
        final List<TestPipeline> opened = new java.util.concurrent.CopyOnWriteArrayList<>();
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(bytes -> {}, () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server =
                servers.start(listener -> listener.service(service), builder -> builder.metrics(metrics));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final Http2Headers headers =
                    RawHttp2Client.grpcHeaders("/" + ByteService.FULL_NAME + "/unary", "application/grpc");
            headers.add("grpc-timeout", "100m");
            final RawHttp2Client.StreamResult result = client.headers(1, headers, false);
            client.data(1, RawHttp2Client.grpcFrame(new byte[] {1}), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.last().get("grpc-status").toString())
                    .isEqualTo(Integer.toString(GrpcStatus.DEADLINE_EXCEEDED.ordinal()));
        }
        assertThat(opened.getFirst().subscriptionCancelled.await(2, TimeUnit.SECONDS))
                .isTrue();
        Await.until(
                Duration.ofSeconds(2),
                () -> metrics.events.contains("callCompleted:grpc:test.Bytes/unary:DEADLINE_EXCEEDED"));
    }

    @Test
    void openThrowsResourceExhausted() {
        final GreeterServiceImpl failing = new GreeterServiceImpl() {
            @NonNull
            @Override
            public Pipeline<? super Bytes> open(
                    @NonNull final Method method,
                    @NonNull final RequestOptions options,
                    @NonNull final Pipeline<? super Bytes> replies) {
                throw new GrpcException(GrpcStatus.RESOURCE_EXHAUSTED);
            }
        };
        final PbjNettyServer server = servers.start(listener -> listener.service(failing));
        assertThatThrownBy(() -> blockingStub(server).sayHello(PBJ))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
    }

    @Test
    void largeMessageAtLimitOk_overLimitResourceExhausted() {
        final int limit = 1000;
        final PbjNettyServer server =
                servers.start(listener -> listener.maxMessageSizeBytes(limit).service(greeter));
        final HelloRequest atLimit =
                HelloRequest.newBuilder().setName("a".repeat(limit - 3)).build();
        assertThat(atLimit.getSerializedSize()).isEqualTo(limit);
        final HelloRequest overLimit =
                HelloRequest.newBuilder().setName("a".repeat(limit - 2)).build();
        final GreeterGrpc.GreeterBlockingStub stub = blockingStub(server);
        assertThat(stub.sayHello(atLimit).getMessage()).endsWith("a");
        assertThatThrownBy(() -> stub.sayHello(overLimit))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.RESOURCE_EXHAUSTED));
    }

    @Test
    void maxConcurrentStreamsRefusesExtra() throws Exception {
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter)
                .http2(Http2Settings.builder().maxConcurrentStreams(1).build()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final String bidiPath = "/greeter.Greeter/sayHelloStreamBidi";
            final RawHttp2Client.StreamResult first =
                    client.headers(1, RawHttp2Client.grpcHeaders(bidiPath, "application/grpc"), false);
            final RawHttp2Client.StreamResult second =
                    client.headers(3, RawHttp2Client.grpcHeaders(bidiPath, "application/grpc"), false);
            assertThat(second.rst.get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.REFUSED_STREAM.code());
            // Finish the first call, then the connection serves another.
            client.data(1, new byte[0], true);
            first.done.get(5, TimeUnit.SECONDS);
            assertThat(first.last().get("grpc-status").toString()).isEqualTo("0");
            final RawHttp2Client.StreamResult third =
                    client.headers(5, RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc"), false);
            client.data(5, RawHttp2Client.grpcFrame(PBJ.toByteArray()), true);
            third.done.get(5, TimeUnit.SECONDS);
            assertThat(third.last().get("grpc-status").toString()).isEqualTo("0");
            assertThat(client.goAway()).isNotDone();
        }
    }

    @Test
    void directModeRunsOnEventLoop() {
        final PbjNettyServer server =
                servers.start(listener -> listener.service(greeter).callbackMode(CallbackMode.DIRECT));
        blockingStub(server).sayHello(PBJ);
        assertThat(greeter.lastThread.get()).startsWith("pbj-netty-worker");
    }

    @Test
    void offloadModeRunsOffEventLoop() {
        final PbjNettyServer server = startGreeter();
        blockingStub(server).sayHello(PBJ);
        assertThat(greeter.lastThread.get()).startsWith("pbj-grpc-");
    }

    @Test
    void stopDrainsInFlightCall() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        greeter.unary = request -> {
            started.countDown();
            try {
                Thread.sleep(1000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return HelloReply.newBuilder().setMessage("drained").build();
        };
        final PbjNettyServer server = startGreeter();
        final ManagedChannel channel = servers.channel(server);
        final CompletableFuture<HelloReply> inFlight = CompletableFuture.supplyAsync(
                () -> GreeterGrpc.newBlockingStub(channel).sayHello(PBJ));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        try (RawHttp2Client idle = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final long stopStart = System.nanoTime();
            final CompletableFuture<Void> stopped =
                    CompletableFuture.runAsync(() -> server.stop(Duration.ofSeconds(5)));
            // Every open connection is told to start no new calls.
            assertThat(idle.goAway().get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.NO_ERROR.code());
            assertThat(inFlight.get(5, TimeUnit.SECONDS).getMessage()).isEqualTo("drained");
            assertThatThrownBy(() -> GreeterGrpc.newBlockingStub(channel)
                            .withDeadlineAfter(2, TimeUnit.SECONDS)
                            .sayHello(PBJ))
                    .isInstanceOf(StatusRuntimeException.class);
            stopped.get(10, TimeUnit.SECONDS);
            assertThat(Duration.ofNanos(System.nanoTime() - stopStart)).isLessThan(Duration.ofSeconds(4));
        }
    }

    @Test
    void metricsConnectionAndCallEvents() throws Exception {
        final RecordingMetrics metrics = new RecordingMetrics();
        final PbjNettyServer server =
                servers.start(listener -> listener.service(greeter), builder -> builder.metrics(metrics));
        final ManagedChannel channel = servers.channel(server);
        GreeterGrpc.newBlockingStub(channel).sayHello(PBJ);
        channel.shutdown();
        assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        final String call = "grpc:greeter.Greeter/sayHello";
        Await.until(Duration.ofSeconds(5), () -> metrics.events.contains("connectionClosed:grpc"));
        assertThat(metrics.events)
                .containsSubsequence(
                        "connectionOpened:grpc",
                        "callStarted:" + call,
                        "messageReceived:" + call,
                        "messageSent:" + call,
                        "callCompleted:" + call + ":OK",
                        "connectionClosed:grpc");
    }

    /** Collects reply messages and completion. */
    private static final class ReplyCollector implements StreamObserver<HelloReply> {
        final List<String> replies = new java.util.concurrent.CopyOnWriteArrayList<>();
        final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public void onNext(final HelloReply value) {
            replies.add(value.getMessage());
        }

        @Override
        public void onError(final Throwable t) {
            done.completeExceptionally(t);
        }

        @Override
        public void onCompleted() {
            done.complete(null);
        }
    }
}
