// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.grpc.helidon.PbjRouting;
import com.hedera.pbj.grpc.netty.ConnectionSettings;
import com.hedera.pbj.grpc.netty.Http2Settings;
import com.hedera.pbj.grpc.netty.PbjListener;
import com.hedera.pbj.grpc.netty.PbjNettyServer;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Server;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.helidon.webserver.WebServer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The life of calls and connections of {@link PbjNettyGrpcClient}: cancel, deadlines, close, server loss and restart,
 * keepalive, idle timeout, h2c upgrade, many threads, backpressure, and moving calls off connections the server is
 * draining.
 */
@Timeout(60)
class NettyGrpcClientLifecycleTest {
    private static final String HOST = InetAddress.getLoopbackAddress().getHostAddress();
    private static final String LISTENER = "test";
    private static final String SAY_HELLO = "greeter.Greeter/sayHello";
    private static final String BIDI = "greeter.Greeter/sayHelloStreamBidi";
    private static final HelloRequest PBJ = request("PBJ");
    private static final Bytes HELLO_REPLY = reply("Hello");

    private final List<PbjNettyServer> servers = new ArrayList<>();
    private final List<PbjNettyGrpcClient> clients = new ArrayList<>();
    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (final PbjNettyGrpcClient client : clients) {
            client.close();
        }
        for (final AutoCloseable closeable : closeables) {
            closeable.close();
        }
        for (final PbjNettyServer server : servers) {
            server.stop(Duration.ZERO);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Cancel, deadline, close

    @Test
    void cancelResetsStreamAndServerSeesCancel() throws Exception {
        final List<ServerCall> opened = new CopyOnWriteArrayList<>();
        final PbjNettyServer server = startServer(echoService(opened));
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, ByteService.ByteMethod.bidi.fullName(), replies);
        call.sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        call.cancel();

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.CANCELLED);
        final ServerCall serverCall = opened.getFirst();
        assertThat(serverCall.subscriptionCancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(serverCall.error.get(5, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(
                        GrpcException.class, e -> assertThat(e.status()).isEqualTo(GrpcStatus.CANCELLED));
        // Later sends are dropped, not failed.
        call.sendRequest(PBJ, false);
    }

    @Test
    void deadlineExceededLocally() throws Exception {
        final CompletableFuture<Deadline> serverDeadline = new CompletableFuture<>();
        final Server server = NettyServerBuilder.forAddress(new InetSocketAddress(HOST, 0))
                .addService(new GreeterGrpc.GreeterImplBase() {
                    @Override
                    public void sayHello(final HelloRequest request, final StreamObserver<HelloReply> replies) {
                        // Never replies.
                        serverDeadline.complete(Context.current().getDeadline());
                    }
                })
                .build()
                .start();
        closeables.add(() -> {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        });
        final PbjNettyGrpcClient client = track(
                PbjNettyGrpcClient.builder().target(HOST, server.getPort()).build());
        // Connect first, with a method the server does not implement, so the deadline measures only the call.
        final Replies warmUp = new Replies();
        call(client, "greeter.Greeter/sayHelloStreamReply", warmUp).sendRequest(PBJ, true);
        assertThat(warmUp.awaitError().status()).isEqualTo(GrpcStatus.UNIMPLEMENTED);

        final Replies replies = new Replies();
        final long start = System.nanoTime();
        client.createCall(SAY_HELLO, ProtoCodec.REQUEST, ProtoCodec.REPLY, replies, Map.of(), Duration.ofMillis(100))
                .sendRequest(PBJ, true);

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.DEADLINE_EXCEEDED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(300));
        assertThat(replies.events).containsExactly("onError");
        // The server got the deadline in grpc-timeout.
        final Deadline deadline = serverDeadline.get(5, TimeUnit.SECONDS);
        assertThat(deadline).isNotNull();
        assertThat(deadline.timeRemaining(TimeUnit.MILLISECONDS)).isLessThanOrEqualTo(100);
    }

    @Test
    void closeCancelsOpenCalls() throws Exception {
        final List<ServerCall> opened = new CopyOnWriteArrayList<>();
        final PbjNettyServer server = startServer(echoService(opened));
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final List<Replies> calls = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final Replies replies = new Replies();
            call(client, ByteService.ByteMethod.bidi.fullName(), replies).sendRequest(PBJ, false);
            replies.firstReply.get(10, TimeUnit.SECONDS);
            calls.add(replies);
        }

        client.close();

        for (final Replies replies : calls) {
            assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.CANCELLED);
        }
        for (final ServerCall serverCall : opened) {
            assertThat(serverCall.subscriptionCancelled.await(5, TimeUnit.SECONDS))
                    .isTrue();
        }
        assertThat(client.connectionCount()).isZero();
    }

    @Test
    void cancelBeforeConnectCompletes() throws Exception {
        final EventLoopGroup foreign = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> foreign.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync());
        // Accepts TCP connections but never answers, so the TLS handshake never completes.
        final ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closeables.add(silent);
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, silent.getLocalPort())
                .tls(PbjClientTls.insecureTrustAll())
                .connectTimeout(Duration.ofSeconds(20))
                .build());
        final Replies replies = new Replies();
        // On an event loop createCall returns before the connection is open.
        final GrpcCall<HelloRequest, HelloReply> call = foreign.submit(() -> {
                    final GrpcCall<HelloRequest, HelloReply> created = call(client, BIDI, replies);
                    created.sendRequest(PBJ, false);
                    return created;
                })
                .get(5, TimeUnit.SECONDS);

        final long start = System.nanoTime();
        call.cancel();

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.CANCELLED);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(replies.events).containsExactly("onError");
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Server loss, restart and reconnect

    @Test
    void serverStopGivesUnavailable() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final Replies replies = new Replies();
        call(client, BIDI, replies).sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        server.stop(Duration.ZERO);

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    @Test
    void reconnectsAfterServerRestart() throws Exception {
        final PbjNettyServer first = startServer(new GreeterServiceImpl());
        final int port = first.port(LISTENER);
        final PbjNettyGrpcClient client = client(first, builder -> {});
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");

        first.stop(Duration.ZERO);
        assertThat(unaryCall(client, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);

        startServer(listenerOnPort(port).service(new GreeterServiceImpl()), server -> {});
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    @Test
    void reconnectsAfterConnectFailure() throws Exception {
        final int port = unusedPort();
        final PbjNettyGrpcClient client =
                track(PbjNettyGrpcClient.builder().target(HOST, port).build());
        assertThat(unaryCall(client, PBJ).awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);

        startServer(listenerOnPort(port).service(new GreeterServiceImpl()), server -> {});
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    @Test
    void reconnectsAfterServerDropsConnection() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final TcpProxy proxy = new TcpProxy(server.port(LISTENER));
        closeables.add(proxy);
        final PbjNettyGrpcClient client =
                track(PbjNettyGrpcClient.builder().target(HOST, proxy.port()).build());
        final Replies open = new Replies();
        call(client, BIDI, open).sendRequest(PBJ, false);
        open.firstReply.get(10, TimeUnit.SECONDS);

        proxy.dropConnections();

        assertThat(open.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
        assertThat(client.connectionCount()).isEqualTo(1);
    }

    @Test
    void goAwayMovesNewCallsToNewConnectionAndClosesTheOldOne() throws Exception {
        final GoAwayServer server = new GoAwayServer();
        closeables.add(server);
        final PbjNettyGrpcClient client =
                track(PbjNettyGrpcClient.builder().target(HOST, server.port()).build());
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello");

        // The server never closes the connection it sent GOAWAY on: the client does, as it has no calls left.
        server.firstConnectionClosed.get(5, TimeUnit.SECONDS);
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello");
        assertThat(server.accepted.get()).isEqualTo(2);
    }

    /** Calls never fail when the server keeps draining connections by age: calls it never saw move to a new one. */
    @Test
    void maxConnectionAgeUnderLoadHasNoFailures() throws Exception {
        assertNoFailuresWhileConnectionsAgeOut(Http2Settings.DEFAULT, 8);
    }

    /**
     * As {@link #maxConnectionAgeUnderLoadHasNoFailures}, with calls waiting for the server's one-stream limit, which
     * a {@code GOAWAY} fails before they reach the server.
     */
    @Test
    void maxConnectionAgeWithQueuedCallsHasNoFailures() throws Exception {
        assertNoFailuresWhileConnectionsAgeOut(
                Http2Settings.builder().maxConcurrentStreams(1).build(), 16);
    }

    private void assertNoFailuresWhileConnectionsAgeOut(final Http2Settings http2, final int threads) throws Exception {
        final Set<SocketAddress> connections = ConcurrentHashMap.newKeySet();
        final ByteService service = new ByteService((method, options, replies) -> {
            connections.add(options.remoteAddress());
            return new ServerCall(replies, true);
        });
        final PbjNettyServer server = startServer(
                listenerBuilder()
                        .service(service)
                        .http2(http2)
                        .connection(ConnectionSettings.builder()
                                .maxConnectionAge(Duration.ofMillis(150))
                                .maxConnectionAgeGrace(Duration.ofSeconds(10))
                                .build()),
                builder -> {});
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final AtomicInteger succeeded = new AtomicInteger();
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                done.add(pool.submit(() -> {
                    while (System.nanoTime() < end) {
                        final Replies replies = new Replies();
                        call(client, ByteService.ByteMethod.unary.fullName(), replies)
                                .sendRequest(PBJ, true);
                        try {
                            replies.awaitSuccess();
                            succeeded.incrementAndGet();
                        } catch (final ExecutionException e) {
                            failures.add(e.getCause());
                        } catch (final Exception e) {
                            failures.add(e);
                        }
                    }
                    return null;
                }));
            }
            for (final Future<?> future : done) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(failures)
                .as(() -> failures.stream()
                        .limit(3)
                        .map(NettyGrpcClientLifecycleTest::describe)
                        .toList()
                        .toString())
                .isEmpty();
        assertThat(succeeded.get()).isGreaterThan(100);
        // Connections were really replaced, several times.
        assertThat(connections.size()).isGreaterThan(3);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Keepalive and idle timeout

    @Test
    void keepAliveDetectsDeadPeer() throws Exception {
        final PbjNettyServer server = startServer(
                listenerBuilder().service(new GreeterServiceImpl()).connection(permissivePings()), builder -> {});
        final TcpProxy proxy = new TcpProxy(server.port(LISTENER));
        closeables.add(proxy);
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, proxy.port())
                .keepAlive(Duration.ofMillis(200), Duration.ofMillis(300))
                .build());
        final Replies replies = new Replies();
        call(client, BIDI, replies).sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        proxy.blackHole();

        final long start = System.nanoTime();
        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void keepAliveKeepsQuietCallOpen() throws Exception {
        final PbjNettyServer server = startServer(
                listenerBuilder().service(new GreeterServiceImpl()).connection(permissivePings()), builder -> {});
        final PbjNettyGrpcClient client =
                client(server, builder -> builder.keepAlive(Duration.ofMillis(200), Duration.ofMillis(500)));
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        call.sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        Thread.sleep(1_500);

        assertThat(replies.done).isNotDone();
        call.sendRequest(request("again"), true);
        assertThat(replies.awaitSuccess()).containsExactly("Hello PBJ", "Hello again");
    }

    @Test
    void idleTimeoutOffByDefault() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        call.sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);

        Thread.sleep(5_000);

        assertThat(replies.done).isNotDone();
        call.sendRequest(request("again"), true);
        assertThat(replies.awaitSuccess()).containsExactly("Hello PBJ", "Hello again");
    }

    @Test
    void idleTimeoutWhenSet() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final PbjNettyGrpcClient client = client(server, builder -> builder.idleTimeout(Duration.ofMillis(300)));
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        call.sendRequest(PBJ, false);
        replies.firstReply.get(10, TimeUnit.SECONDS);
        final long quietSince = System.nanoTime();

        final GrpcException error = replies.awaitError();

        assertThat(error.status()).isEqualTo(GrpcStatus.UNAVAILABLE);
        assertThat(Duration.ofNanos(System.nanoTime() - quietSince))
                .isBetween(Duration.ofMillis(200), Duration.ofSeconds(2));
        // Other calls are not affected.
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
    }

    // -----------------------------------------------------------------------------------------------------------------
    // h2c upgrade

    @Test
    void h2cUpgradeWhenPriorKnowledgeFalse() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final PbjNettyGrpcClient client = client(server, builder -> builder.priorKnowledge(false));
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
        assertBidi(client);
        assertThat(client.connectionCount()).isEqualTo(1);
    }

    @Test
    void h2cUpgradeWithHelidonServer() throws Exception {
        final WebServer helidon = WebServer.builder()
                .host(HOST)
                .port(0)
                .addRouting(PbjRouting.builder().service(new GreeterServiceImpl()))
                .build()
                .start();
        closeables.add(helidon::stop);
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, helidon.port())
                .priorKnowledge(false)
                .build());
        assertThat(unaryCall(client, PBJ).awaitSuccess()).containsExactly("Hello PBJ");
        assertBidi(client);
    }

    @Test
    void h2cUpgradeStartsWithAnHttp1UpgradeRequest() throws Exception {
        final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closeables.add(listener);
        final PbjNettyGrpcClient client = track(PbjNettyGrpcClient.builder()
                .target(HOST, listener.getLocalPort())
                .priorKnowledge(false)
                .connectTimeout(Duration.ofSeconds(2))
                .build());
        final Replies replies = new Replies();
        final CompletableFuture<Void> called = CompletableFuture.runAsync(
                () -> call(client, SAY_HELLO, replies).sendRequest(PBJ, true));

        final String head;
        try (Socket socket = listener.accept()) {
            head = readHead(socket.getInputStream()).toLowerCase(Locale.ROOT);
        }

        assertThat(head).startsWith("options * http/1.1\r\n");
        assertThat(head).contains("\r\nupgrade: h2c\r\n").contains("\r\nhttp2-settings: ");
        called.get(5, TimeUnit.SECONDS);
        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Threads and backpressure

    /** One client, 32 threads, 1000 unary calls each: every call succeeds. */
    @Test
    @Timeout(120)
    void concurrentCallsFromManyThreads() throws Exception {
        final PbjNettyServer server = startServer(new GreeterServiceImpl());
        final PbjNettyGrpcClient client = client(server, builder -> {});
        final int threads = 32;
        final int callsPerThread = 1000;
        final AtomicInteger succeeded = new AtomicInteger();
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            final List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int thread = t;
                done.add(pool.submit(() -> {
                    for (int i = 0; i < callsPerThread; i++) {
                        final String name = thread + "-" + i;
                        assertThat(unaryCall(client, request(name)).awaitSuccess())
                                .containsExactly("Hello " + name);
                        succeeded.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (final Future<?> future : done) {
                future.get(100, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(succeeded.get()).isEqualTo(threads * callsPerThread);
        assertThat(client.connectionCount()).isEqualTo(1);
    }

    @Test
    void slowServerBlocksSender() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        closeables.add(release::countDown);
        final AtomicInteger received = new AtomicInteger();
        final PbjNettyServer server = startServer(slowReader(release, received), builder -> {});
        final PbjNettyGrpcClient client =
                client(server, builder -> builder.maxPendingOutboundBytesPerStream(64 * 1024));
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, ByteService.ByteMethod.bidi.fullName(), replies);
        final HelloRequest kib = request("x".repeat(1024));
        final int messages = 2_000;
        final AtomicInteger sent = new AtomicInteger();
        final Thread sender = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < messages; i++) {
                call.sendRequest(kib, i == messages - 1);
                sent.incrementAndGet();
            }
        });

        // The sender stops: the server's windows and the client's pending limit are full.
        awaitStable(sent);
        assertThat(sender.getState()).isIn(Thread.State.TIMED_WAITING, Thread.State.WAITING);
        // At most the server's two 64 KiB windows and the client's 64 KiB limit, and a few messages more.
        assertThat(sent.get()).isLessThan(250);

        release.countDown();
        sender.join(TimeUnit.SECONDS.toMillis(20));
        assertThat(sent.get()).isEqualTo(messages);
        replies.awaitSuccess();
        assertThat(received.get()).isEqualTo(messages);
    }

    @Test
    void writeTimeoutFailsBlockedSender() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        closeables.add(release::countDown);
        final PbjNettyServer server = startServer(slowReader(release, new AtomicInteger()), builder -> {});
        final PbjNettyGrpcClient client = client(server, builder -> builder.maxPendingOutboundBytesPerStream(64 * 1024)
                .writeTimeout(Duration.ofMillis(300)));
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, ByteService.ByteMethod.bidi.fullName(), replies);
        final HelloRequest kib = request("x".repeat(1024));
        final CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> {
            for (int i = 0; i < 2_000; i++) {
                call.sendRequest(kib, false);
            }
        });

        assertThat(replies.awaitError().status()).isEqualTo(GrpcStatus.UNAVAILABLE);
        // The sender is released, and what it sends after the failure is dropped.
        sending.get(10, TimeUnit.SECONDS);
    }

    // -----------------------------------------------------------------------------------------------------------------

    private static HelloRequest request(final String name) {
        return HelloRequest.newBuilder().setName(name).build();
    }

    private static Bytes reply(final String message) {
        return Bytes.wrap(HelloReply.newBuilder().setMessage(message).build().toByteArray());
    }

    /** A service that replies "Hello" to each request and records each call it opens. */
    private static ByteService echoService(final List<ServerCall> opened) {
        return new ByteService((method, options, replies) -> {
            final ServerCall call = new ServerCall(replies, true);
            opened.add(call);
            return call;
        });
    }

    /** A listener whose service blocks in {@code onNext} until released, behind small HTTP/2 windows. */
    private PbjListener.Builder slowReader(final CountDownLatch release, final AtomicInteger received) {
        final ByteService service = new ByteService((method, options, replies) -> new ServerCall(replies, false) {
            @Override
            public void onNext(final Bytes item) {
                try {
                    release.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                received.incrementAndGet();
            }
        });
        return listenerBuilder()
                .service(service)
                .maxMessageSizeBytes(64 * 1024)
                .http2(Http2Settings.builder()
                        .initialWindowSize(64 * 1024)
                        .connectionWindowSize(64 * 1024)
                        .build());
    }

    /** Wait until a counter has not moved for half a second. */
    private static void awaitStable(final AtomicInteger counter) throws InterruptedException {
        int last = -1;
        while (counter.get() != last) {
            last = counter.get();
            Thread.sleep(500);
        }
    }

    /** A failure and its causes, for assertion messages. */
    private static String describe(final Throwable failure) {
        final StringBuilder description = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            description.append(t instanceof final GrpcException e ? "GrpcException(" + e.status() + ")" : t.toString());
            description.append(t.getCause() != null ? " <- " : "");
        }
        return description.toString();
    }

    private static ConnectionSettings permissivePings() {
        return ConnectionSettings.builder()
                .permitKeepAliveTime(Duration.ofMillis(50))
                .permitKeepAliveWithoutCalls(true)
                .build();
    }

    private PbjNettyServer startServer(final ByteService service) {
        return startServer(listenerBuilder().service(service), builder -> {});
    }

    private PbjNettyServer startServer(final GreeterServiceImpl greeter) {
        return startServer(listenerBuilder().service(greeter), builder -> {});
    }

    private static PbjListener.Builder listenerBuilder() {
        return listenerOnPort(0);
    }

    private static PbjListener.Builder listenerOnPort(final int port) {
        return PbjListener.builder(LISTENER).bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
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

    private static Replies unaryCall(final PbjNettyGrpcClient client, final HelloRequest request) {
        final Replies replies = new Replies();
        call(client, SAY_HELLO, replies).sendRequest(request, true);
        return replies;
    }

    private static void assertBidi(final PbjNettyGrpcClient client) throws Exception {
        final Replies replies = new Replies();
        final GrpcCall<HelloRequest, HelloReply> call = call(client, BIDI, replies);
        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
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

    /** Read an HTTP/1.1 request head, up to the blank line. */
    private static String readHead(final InputStream in) throws IOException {
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        final byte[] end = {'\r', '\n', '\r', '\n'};
        int b;
        while (matched < end.length && (b = in.read()) >= 0) {
            head.write(b);
            matched = b == end[matched] ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }

    /**
     * The server side of a call: records an error and the cancel of its reply subscription, and replies "Hello" to
     * each request if asked.
     */
    private static class ServerCall implements Pipeline<Bytes> {
        final CompletableFuture<Throwable> error = new CompletableFuture<>();
        final CountDownLatch subscriptionCancelled = new CountDownLatch(1);
        private final Pipeline<? super Bytes> replies;
        private final boolean echo;

        ServerCall(final Pipeline<? super Bytes> replies, final boolean echo) {
            this.replies = replies;
            this.echo = echo;
            replies.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(final long n) {}

                @Override
                public void cancel() {
                    subscriptionCancelled.countDown();
                }
            });
        }

        @Override
        public void onSubscribe(@NonNull final Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final Bytes item) {
            if (echo) {
                replies.onNext(HELLO_REPLY);
            }
        }

        @Override
        public void onError(final Throwable throwable) {
            error.complete(throwable);
        }

        @Override
        public void clientEndStreamReceived() {
            replies.onComplete();
        }

        @Override
        public void onComplete() {}
    }
}
