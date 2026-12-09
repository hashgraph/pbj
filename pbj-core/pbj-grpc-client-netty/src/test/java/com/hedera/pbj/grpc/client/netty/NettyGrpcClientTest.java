// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.Http2Settings;
import com.hedera.pbj.grpc.netty.PbjListener;
import com.hedera.pbj.grpc.netty.PbjNettyServer;
import com.hedera.pbj.grpc.netty.PbjTlsConfig;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import edu.umd.cs.findbugs.annotations.NonNull;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Calls the greeter with {@link PbjNettyGrpcClient}, against the PBJ Netty server and an io.grpc server. */
@Timeout(30)
class NettyGrpcClientTest {
    private static final String HOST = InetAddress.getLoopbackAddress().getHostAddress();
    private static final String SAY_HELLO = "greeter.Greeter/sayHello";
    private static final String STREAM_REPLY = "greeter.Greeter/sayHelloStreamReply";
    private static final String STREAM_REQUEST = "greeter.Greeter/sayHelloStreamRequest";
    private static final String BIDI = "greeter.Greeter/sayHelloStreamBidi";
    private static final HelloRequest PBJ = request("PBJ");

    /** The name prefix of the threads of a client's own event loop. */
    private static final String CLIENT_EVENT_LOOP = "pbj-netty-client";

    private final RecordingGreeter greeter = new RecordingGreeter();
    private final List<PbjNettyServer> servers = new ArrayList<>();
    private final List<PbjNettyGrpcClient> clients = new ArrayList<>();
    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (final PbjNettyGrpcClient client : clients) {
            client.close();
        }
        for (final PbjNettyServer server : servers) {
            server.stop(Duration.ZERO);
        }
        for (final AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Against the PBJ Netty server

    @Test
    void unary() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    @Test
    void serverStreaming() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final Replies replies = new Replies();
        call(client, STREAM_REPLY, replies).sendRequest(PBJ, true);
        assertThat(replies.awaitSuccess()).hasSize(10).containsOnly("Hello!");
    }

    @Test
    void clientStreaming() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, STREAM_REQUEST, replies);
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            names.add("n" + i);
            call.sendRequest(request("n" + i), false);
        }
        call.completeRequests();
        assertThat(replies.awaitSuccess()).containsExactly("Hello " + String.join(", ", names));
    }

    @Test
    void bidi() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        assertBidi(client);
    }

    @Test
    void metadataSent() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final Replies replies = new Replies();
        client.createCall(
                        SAY_HELLO, ProtoCodec.REQUEST, ProtoCodec.REPLY, replies, Map.of("x-correlation-id", "abc-123"))
                .sendRequest(PBJ, true);
        replies.awaitSuccess();
        assertThat(greeter.lastOptions.get().metadata()).containsEntry("x-correlation-id", "abc-123");
    }

    @Test
    void zstdCompression() throws Exception {
        final RecordingMetrics metrics = new RecordingMetrics();
        // The server compresses replies with zstd, because the client accepts it.
        final GrpcServiceOptions zstdReplies = new GrpcServiceOptions(
                "zstd", GrpcServiceOptions.DEFAULT.acceptEncodings(), 1024 * 1024, Map.of(), null);
        final PbjNettyServer server = startServer(
                listenerBuilder().service(greeter, zstdReplies), serverBuilder -> serverBuilder.metrics(metrics));
        final PbjNettyGrpcClient client = client(server, builder -> builder.encoding("zstd"));
        final String name = "a".repeat(100_000);

        assertThat(unaryCall(client, request(name)).awaitSuccess()).containsExactly("Hello " + name);
        // Both messages were far smaller on the wire than uncompressed.
        assertThat(metrics.receivedBytes.get()).isLessThan(1_000);
        assertThat(metrics.sentBytes.get()).isLessThan(1_000);
    }

    @Test
    void serverErrorBecomesGrpcException() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        greeter.errorToThrow = GrpcStatus.NOT_FOUND;
        final Replies replies = unaryCall(client, PBJ);
        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.NOT_FOUND);
    }

    @Test
    void endStreamReceivedCalledOnClient() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final Replies replies = unaryCall(client, PBJ);
        replies.awaitSuccess();
        assertThat(replies.events).containsExactly("onNext", "clientEndStreamReceived", "onComplete");
    }

    @Test
    void manyCallsShareOneConnection() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final List<Replies> calls = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            final Replies replies = new Replies();
            call(client, BIDI, replies).sendRequest(request(Integer.toString(i)), false);
            calls.add(replies);
        }
        for (final Replies replies : calls) {
            replies.firstReply.get(10, TimeUnit.SECONDS);
        }
        assertThat(client.connectionCount()).isEqualTo(1);
    }

    @Test
    void repliesAreOffloadedByDefault() throws Exception {
        final PbjNettyGrpcClient client = client(startServer(listener -> {}), builder -> {});
        final Replies replies = unaryCall(client, PBJ);
        replies.awaitSuccess();
        assertThat(replies.threads).allMatch(name -> name.startsWith("pbj-grpc-client-"));
    }

    @Test
    void directCallbacksRunOnTheEventLoopEvenWhenCancelledElsewhere() throws Exception {
        final PbjNettyGrpcClient client = client(
                startServer(listener -> {}), builder -> builder.callbackExecutor(GrpcServiceOptions.DIRECT_EXECUTOR));
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        call.sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        // Cancel from the test thread: the error must still be delivered on the event loop, never here.
        call.cancel();

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.CANCELLED);
        assertThat(replies.threads).isNotEmpty().allMatch(name -> name.startsWith(CLIENT_EVENT_LOOP));
    }

    @Test
    void createCallOnAnEventLoopDoesNotBlock() throws Exception {
        final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync());
        final PbjNettyServer server = startServer(listener -> {});

        // A live server: the call connects asynchronously and succeeds.
        final PbjNettyGrpcClient live =
                client(server, builder -> builder.eventLoopGroup(group, NioSocketChannel.class));
        final Replies liveReplies = new Replies();
        group.submit(() -> call(live, SAY_HELLO, liveReplies).sendRequest(PBJ, true))
                .get(1, TimeUnit.SECONDS);
        assertThat(liveReplies.awaitSuccess()).containsExactly("Hello PBJ");

        // Nothing listening: createCall returns at once on the event loop and the call fails.
        final PbjNettyGrpcClient dead = track(PbjNettyGrpcClient.builder()
                .target(HOST, unusedPort())
                .eventLoopGroup(group, NioSocketChannel.class)
                .build());
        final Replies deadReplies = new Replies();
        final long start = System.nanoTime();
        group.submit(() -> call(dead, SAY_HELLO, deadReplies).sendRequest(PBJ, true))
                .get(1, TimeUnit.SECONDS);
        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.MILLISECONDS.toNanos(500));
        assertThat(deadReplies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    @Test
    void foreignEventLoopsNeverBlock() throws Exception {
        final EventLoopGroup foreign = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> foreign.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync());
        // Accepts TCP connections in its backlog but never answers, so the TLS handshake never completes.
        final ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closeables.add(silent);
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, silent.getLocalPort())
                .tls(PbjClientTls.insecureTrustAll())
                .connectTimeout(Duration.ofSeconds(20))
                .writeTimeout(Duration.ofSeconds(20))
                .maxPendingOutboundBytesPerStream(1024)
                .build());
        final Replies replies = new Replies();
        final HelloRequest big = request("x".repeat(2000));

        // From another library's event loop: neither the connect wait nor backpressure may block it.
        final long start = System.nanoTime();
        foreign.submit(() -> {
                    final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
                    for (int i = 0; i < 3; i++) {
                        call.sendRequest(big, false);
                    }
                })
                .get(5, TimeUnit.SECONDS);
        assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(2));
        // More than twice the limit behind on an event loop fails the call rather than waiting.
        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);

        // Closing from a foreign event loop does not wait for the client's own event loop to stop.
        foreign.submit(client::close).get(2, TimeUnit.SECONDS);
    }

    @Test
    void connectFailureIsUnavailable() throws Exception {
        final PbjNettyGrpcClient client =
                track(PbjNettyGrpcClient.builder().target(HOST, unusedPort()).build());
        assertThat(unaryCall(client, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Against an io.grpc server

    @Test
    void interopUnaryAndBidiWithIoGrpcServer() throws Exception {
        final Server server = NettyServerBuilder.forAddress(new InetSocketAddress(HOST, 0))
                .addService(new IoGrpcGreeter())
                .build()
                .start();
        closeables.add(() -> {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        });
        final PbjNettyGrpcClient client = track(
                PbjNettyGrpcClient.builder().target(HOST, server.getPort()).build());

        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
        assertBidi(client);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // TLS

    @Test
    void tlsSystemTrustFailsForSelfSigned() throws Exception {
        final PbjNettyGrpcClient client = client(startTlsServer(), builder -> builder.tls(PbjClientTls.system()));
        assertThat(unaryCall(client, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    @Test
    void tlsWithTrustManager() throws Exception {
        final PbjClientTls tls = PbjClientTls.of(testCaTrust());
        final PbjNettyGrpcClient client = client(startTlsServer(), builder -> builder.tls(tls));
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
        assertBidi(client);
    }

    @Test
    void tlsHostnameVerificationFailsForTheWrongName() throws Exception {
        final PbjNettyServer server = startTlsServer();
        // The server certificate names localhost and 127.0.0.1; the authority is the name checked.
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, server.port(LISTENER))
                .tls(PbjClientTls.of(testCaTrust()))
                .authority("not-the-server.example")
                .build());
        assertThat(unaryCall(client, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);

        final PbjNettyGrpcClient unchecked = track(PbjNettyGrpcClient.builder()
                .target(HOST, server.port(LISTENER))
                .tls(PbjClientTls.of(testCaTrust()))
                .authority("not-the-server.example")
                .hostnameVerification(false)
                .build());
        assertThat(unaryCall(unchecked, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    @Test
    void tlsWithSslContextChecksTheHostName() throws Exception {
        final SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, testCaTrust().getTrustManagers(), null);
        final PbjNettyServer server = startTlsServer();

        final PbjNettyGrpcClient client = client(server, builder -> builder.tls(PbjClientTls.of(sslContext)));
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");

        final PbjNettyGrpcClient wrongName = client(
                server, builder -> builder.tls(PbjClientTls.of(sslContext)).authority("not-the-server.example"));
        assertThat(unaryCall(wrongName, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    @Test
    void messagesLargerThanTheFlowControlWindowsArrive() throws Exception {
        final int window = 16 * 1024;
        final GrpcServiceOptions largeRequests = new GrpcServiceOptions(
                GrpcCompression.IDENTITY, GrpcServiceOptions.DEFAULT.acceptEncodings(), 1024 * 1024, Map.of(), null);
        final PbjNettyServer server = startServer(
                listenerBuilder()
                        .service(greeter, largeRequests)
                        .http2(Http2Settings.builder().initialWindowSize(window).build()),
                serverBuilder -> {});
        final PbjNettyGrpcClient client = client(server, builder -> builder.initialWindowSize(window));
        // Both the request and the reply are many times larger than the stream windows.
        final String name = "a".repeat(10 * window);

        assertThat(unaryCall(client, request(name)).awaitSuccess()).containsExactly("Hello " + name);
    }

    @Test
    void maxFieldSizeIsPassedToTheReplyCodec() throws Exception {
        final PbjNettyServer server = startServer(listener -> {});
        final int maxFieldSize = 3 * Codec.DEFAULT_MAX_SIZE;

        assertThat(replyCodecMaxSize(client(server, builder -> {}))).isEqualTo(Codec.DEFAULT_MAX_SIZE);
        assertThat(replyCodecMaxSize(client(server, builder -> builder.maxFieldSize(maxFieldSize))))
                .isEqualTo(maxFieldSize);
    }

    @Test
    void insecureTrustAll() throws Exception {
        final PbjNettyGrpcClient client =
                client(startTlsServer(), builder -> builder.tls(PbjClientTls.insecureTrustAll()));
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    // -----------------------------------------------------------------------------------------------------------------

    private static final String LISTENER = "test";

    private static HelloRequest request(final String name) {
        return HelloRequest.newBuilder().setName(name).build();
    }

    /** Start a server with the greeter. */
    private PbjNettyServer startServer(final Consumer<PbjListener.Builder> listener) {
        final PbjListener.Builder listenerBuilder = listenerBuilder().service(greeter);
        listener.accept(listenerBuilder);
        return startServer(listenerBuilder, server -> {});
    }

    private static PbjListener.Builder listenerBuilder() {
        return PbjListener.builder(LISTENER).bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    private PbjNettyServer startServer(
            final PbjListener.Builder listenerBuilder, final Consumer<PbjNettyServer.Builder> server) {
        final PbjNettyServer.Builder serverBuilder = PbjNettyServer.builder().listener(listenerBuilder.build());
        server.accept(serverBuilder);
        final PbjNettyServer started = serverBuilder.build();
        servers.add(started);
        started.start();
        return started;
    }

    private PbjNettyServer startTlsServer() {
        final PbjTlsConfig tls = PbjTlsConfig.fromPem(resource("server.crt"), resource("server.key"))
                .build();
        return startServer(listener -> listener.tls(tls));
    }

    private PbjNettyGrpcClient client(
            final PbjNettyServer server, final Consumer<PbjNettyGrpcClient.Builder> configure) {
        final PbjNettyGrpcClient.Builder builder = PbjNettyGrpcClient.builder().target(HOST, server.port(LISTENER));
        configure.accept(builder);
        return track(builder.build());
    }

    private PbjNettyGrpcClient track(final PbjNettyGrpcClient client) {
        clients.add(client);
        return client;
    }

    private static GrpcCall<HelloRequest, HelloReply> call(
            final PbjNettyGrpcClient client, final String method, final Pipeline<HelloReply> replies) {
        return client.createCall(method, ProtoCodec.REQUEST, ProtoCodec.REPLY, replies, Map.of());
    }

    /** Make a unary call and return the {@code maxSize} the client passed to the reply codec. */
    private static int replyCodecMaxSize(final PbjNettyGrpcClient client) throws Exception {
        final AtomicInteger maxSize = new AtomicInteger(-1);
        final Codec<HelloReply> replyCodec = new Codec<>() {
            @NonNull
            @Override
            protected HelloReply parseImpl(
                    @NonNull final ReadableSequentialData input,
                    final boolean strictMode,
                    final boolean parseUnknownFields,
                    final int maxDepth,
                    final int maxFieldSize)
                    throws ParseException {
                maxSize.set(maxFieldSize);
                return ProtoCodec.REPLY.parse(input);
            }

            @Override
            protected void writeImpl(@NonNull final HelloReply item, @NonNull final WritableSequentialData output) {
                throw new UnsupportedOperationException();
            }

            @Override
            protected long writeImpl(
                    @NonNull final HelloReply item, @NonNull final RandomAccessData output, final long offset) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int measureRecord(final HelloReply item) {
                return item.getSerializedSize();
            }

            @Override
            public HelloReply getDefaultInstance() {
                return HelloReply.getDefaultInstance();
            }
        };
        final Replies replies = new Replies();
        client.createCall(SAY_HELLO, ProtoCodec.REQUEST, replyCodec, replies, Map.of())
                .sendRequest(PBJ, true);
        assertThat(replies.awaitSuccess()).containsExactly("Hello PBJ");
        return maxSize.get();
    }

    private static Replies unaryCall(final PbjNettyGrpcClient client, final HelloRequest request) {
        final Replies replies = new Replies();
        call(client, SAY_HELLO, replies).sendRequest(request, true);
        return replies;
    }

    private static void assertBidi(final PbjNettyGrpcClient client) throws Exception {
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            expected.add("Hello " + i);
            call.sendRequest(request(Integer.toString(i)), false);
        }
        call.completeRequests();
        assertThat(replies.awaitSuccess()).containsExactlyElementsOf(expected);
    }

    private static int unusedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static Path resource(final String name) {
        try {
            return Path.of(Objects.requireNonNull(NettyGrpcClientTest.class.getResource("/tls/" + name))
                    .toURI());
        } catch (final URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A trust manager that trusts the test CA, which signed the server certificate. */
    private static TrustManagerFactory testCaTrust() throws IOException, GeneralSecurityException {
        final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream in = Files.newInputStream(resource("ca.crt"))) {
            store.setCertificateEntry(
                    "ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory;
    }

    /** The greeter, recording the request options of each call. */
    static final class RecordingGreeter extends GreeterServiceImpl {
        final AtomicReference<RequestOptions> lastOptions = new AtomicReference<>();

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

    /** The greeter on io.grpc: unary and bidi. */
    private static final class IoGrpcGreeter extends GreeterGrpc.GreeterImplBase {
        @Override
        public void sayHello(final HelloRequest request, final StreamObserver<HelloReply> replies) {
            replies.onNext(HelloReply.newBuilder()
                    .setMessage("Hello " + request.getName())
                    .build());
            replies.onCompleted();
        }

        @Override
        public StreamObserver<HelloRequest> sayHelloStreamBidi(final StreamObserver<HelloReply> replies) {
            return new StreamObserver<>() {
                @Override
                public void onNext(final HelloRequest request) {
                    replies.onNext(HelloReply.newBuilder()
                            .setMessage("Hello " + request.getName())
                            .build());
                }

                @Override
                public void onError(final Throwable t) {
                    // The client went away.
                }

                @Override
                public void onCompleted() {
                    replies.onCompleted();
                }
            };
        }
    }
}
