// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.netty.ByteService.ByteMethod;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import io.netty.handler.codec.http2.Http2Error;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Cancellation, reset isolation and flow control in both directions. */
@Timeout(60)
class NettyServerFlowControlTest {
    private static final int KIB = 1024;
    private static final byte[] HELLO = {1, 2, 3};

    private final TestServers servers = new TestServers();
    private final List<TestPipeline> opened = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws InterruptedException {
        servers.close();
    }

    /** Echo every request; complete when the client does. Records each call's request pipeline in {@link #opened}. */
    private Pipeline<? super Bytes> echo(final Pipeline<? super Bytes> replies) {
        final TestPipeline pipeline = new TestPipeline(replies::onNext, replies::onComplete);
        replies.onSubscribe(pipeline.subscription());
        opened.add(pipeline);
        return pipeline;
    }

    /** Hold every call open without replying, recording its request pipeline in {@link #opened}. */
    private Pipeline<? super Bytes> hold(final Pipeline<? super Bytes> replies) {
        final TestPipeline pipeline = new TestPipeline(bytes -> {}, () -> {});
        replies.onSubscribe(pipeline.subscription());
        opened.add(pipeline);
        return pipeline;
    }

    @Test
    void halfClosedServerStreamCancelledOnReset() throws Exception {
        final CountDownLatch requested = new CountDownLatch(1);
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(bytes -> requested.countDown(), () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service));
        final ManagedChannel channel = servers.channel(server);
        final ClientCall<byte[], byte[]> call =
                channel.newCall(ByteMethod.serverStream.descriptor(), CallOptions.DEFAULT);
        final CompletableFuture<Status> closed = start(call);
        call.sendMessage(HELLO);
        call.halfClose();
        call.request(1);
        // The server stream is idle and the client has finished sending: nothing would ever be written.
        assertThat(requested.await(5, TimeUnit.SECONDS)).isTrue();
        call.cancel("client gave up", null);
        assertThat(opened.getFirst().subscriptionCancelled.await(2, TimeUnit.SECONDS))
                .isTrue();
        assertThat(closed.get(5, TimeUnit.SECONDS).getCode()).isEqualTo(Status.Code.CANCELLED);
    }

    @Test
    void resetOfOlderStreamDoesNotAffectNewer() throws Exception {
        final RecordingMetrics metrics = new RecordingMetrics();
        final ByteService service = new ByteService((method, options, replies) -> echo(replies));
        final PbjNettyServer server =
                servers.start(listener -> listener.service(service), builder -> builder.metrics(metrics));
        final ManagedChannel channel = servers.channel(server);

        final Collector older = new Collector();
        final StreamObserver<byte[]> olderRequests = bidi(channel, older);
        olderRequests.onNext(HELLO);
        older.awaitCount(1);
        final Collector newer = new Collector();
        final StreamObserver<byte[]> newerRequests = bidi(channel, newer);
        newerRequests.onNext(HELLO);
        newer.awaitCount(1);

        olderRequests.onError(new RuntimeException("cancel the older stream"));
        final Throwable olderError = opened.getFirst().error.get(2, TimeUnit.SECONDS);
        assertThat(olderError).isInstanceOfSatisfying(GrpcException.class, e -> assertThat(e.status())
                .isEqualTo(GrpcStatus.CANCELLED));

        newerRequests.onNext(HELLO);
        newer.awaitCount(2);
        newerRequests.onCompleted();
        newer.done.get(5, TimeUnit.SECONDS);
        assertThat(opened.get(1).error).isNotDone();
        assertThat(metrics.count("connectionOpened:grpc")).isEqualTo(1);
        assertThat(metrics.count("connectionClosed:grpc")).isZero();
    }

    @Test
    void parkingHandlerDoesNotStallOthers() throws Exception {
        final CountDownLatch parked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    bytes -> {
                        if (bytes.length() == 0) {
                            parked.countDown();
                            try {
                                release.await();
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        replies.onNext(bytes);
                        replies.onComplete();
                    },
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service));
        final ManagedChannel channel = servers.channel(server);
        final CompletableFuture<byte[]> parkedCall = CompletableFuture.supplyAsync(() -> ClientCalls.blockingUnaryCall(
                channel, ByteMethod.unary.descriptor(), CallOptions.DEFAULT, new byte[0]));
        assertThat(parked.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            final long start = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                final byte[] reply = ClientCalls.blockingUnaryCall(
                        channel,
                        ByteMethod.unary.descriptor(),
                        CallOptions.DEFAULT.withDeadlineAfter(2, TimeUnit.SECONDS),
                        HELLO);
                assertThat(reply).isEqualTo(HELLO);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            assertThat(parkedCall).isNotDone();
        } finally {
            release.countDown();
        }
        assertThat(parkedCall.get(5, TimeUnit.SECONDS)).isEmpty();
    }

    /**
     * A reader that credits one message every 100 ms makes the application's writer thread wait. The reader is a raw
     * HTTP/2 client that grants window by hand: the io.grpc client returns HTTP/2 window as data arrives, whatever
     * the application has requested, so it cannot hold a writer back.
     */
    @Test
    void slowReaderBlocksAppWriter() throws Exception {
        final int messages = 2000;
        final int messageSize = 64 * KIB;
        final AtomicLong longestWriteNanos = new AtomicLong();
        final AtomicInteger written = new AtomicInteger();
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    request -> Thread.ofPlatform().name("app-writer").start(() -> {
                        for (int i = 0; i < messages; i++) {
                            final byte[] message = new byte[messageSize];
                            ByteBuffer.wrap(message).putInt(i);
                            final long start = System.nanoTime();
                            replies.onNext(Bytes.wrap(message));
                            longestWriteNanos.accumulateAndGet(System.nanoTime() - start, Math::max);
                            written.incrementAndGet();
                        }
                        replies.onComplete();
                    }),
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service)
                .connection(ConnectionSettings.builder()
                        .maxPendingOutboundBytesPerStream(256 * KIB)
                        .build()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            client.autoWindowUpdate(false);
            final List<Integer> received = new CopyOnWriteArrayList<>();
            final GrpcDeframer deframer =
                    new GrpcDeframer(2 * messageSize, (flag, message) -> received.add(message.getInt(0)));
            final RawHttp2Client.StreamResult result = client.stream(1);
            result.dataConsumer = data -> {
                final byte[] bytes = new byte[data.readableBytes()];
                data.readBytes(bytes);
                deframer.add(bytes, 0, bytes.length);
            };
            client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.serverStream), "application/grpc"), false);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            // Read one message every 100 ms for two seconds.
            for (int i = 0; i < 20; i++) {
                client.windowUpdate(1, messageSize + 5);
                Thread.sleep(100);
            }
            assertThat(written.get()).isLessThan(messages / 10);
            assertThat(Duration.ofNanos(longestWriteNanos.get())).isGreaterThan(Duration.ofMillis(100));
            // Now read as fast as possible.
            client.autoWindowUpdate(true);
            client.windowUpdate(1, 16 * 1024 * KIB);
            result.done.get(60, TimeUnit.SECONDS);
            assertThat(result.last().get("grpc-status").toString()).isEqualTo("0");
            assertThat(received).hasSize(messages);
            for (int i = 0; i < messages; i++) {
                assertThat(received.get(i)).isEqualTo(i);
            }
        }
    }

    /** An application thread that waits longer than the write timeout has its stream reset and its call cancelled. */
    @Test
    void writeTimeoutCancelsStream() throws Exception {
        final CompletableFuture<Long> writerDone = new CompletableFuture<>();
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    request -> Thread.ofPlatform().start(() -> {
                        final long start = System.nanoTime();
                        for (int i = 0; i < 100; i++) {
                            replies.onNext(Bytes.wrap(new byte[64 * KIB]));
                        }
                        writerDone.complete(System.nanoTime() - start);
                    }),
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service)
                .connection(ConnectionSettings.builder()
                        .maxPendingOutboundBytesPerStream(128 * KIB)
                        .writeTimeout(Duration.ofMillis(300))
                        .build()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            client.autoWindowUpdate(false);
            final RawHttp2Client.StreamResult result = client.headers(
                    1, RawHttp2Client.grpcHeaders(path(ByteMethod.serverStream), "application/grpc"), false);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            assertThat(result.rst.get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.CANCEL.code());
            assertThat(opened.getFirst().subscriptionCancelled.await(2, TimeUnit.SECONDS))
                    .isTrue();
            // The remaining writes are dropped without waiting.
            assertThat(Duration.ofNanos(writerDone.get(5, TimeUnit.SECONDS))).isLessThan(Duration.ofSeconds(3));
            assertThat(client.goAway()).isNotDone();
        }
    }

    /** On the event loop nothing waits: a stream whose reader is more than twice the limit behind is reset. */
    @Test
    void eventLoopWriterFarBehindFailsStream() throws Exception {
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    request -> {
                        // Direct mode: this runs on the event loop.
                        for (int i = 0; i < 100; i++) {
                            replies.onNext(Bytes.wrap(new byte[64 * KIB]));
                        }
                    },
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service)
                .callbackMode(CallbackMode.DIRECT)
                .connection(ConnectionSettings.builder()
                        .maxPendingOutboundBytesPerStream(256 * KIB)
                        .build()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            client.autoWindowUpdate(false);
            final RawHttp2Client.StreamResult result = client.headers(
                    1, RawHttp2Client.grpcHeaders(path(ByteMethod.serverStream), "application/grpc"), false);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            assertThat(result.rst.get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.CANCEL.code());
            assertThat(opened.getFirst().subscriptionCancelled.await(2, TimeUnit.SECONDS))
                    .isTrue();
            assertThat(client.goAway()).isNotDone();
        }
    }

    /**
     * A DIRECT handler running on connection A's event loop relays into a slow stream on connection B, served by
     * another event loop. Loop A must never park waiting for B's reader: B's stream is reset once it is more than
     * twice the limit behind, at once rather than after the write timeout, and connection A stays responsive.
     */
    @Test
    void foreignEventLoopWriterNeverParks() throws Exception {
        final AtomicReference<Pipeline<? super Bytes>> slowReplies = new AtomicReference<>();
        final CompletableFuture<String> slowLoop = new CompletableFuture<>();
        final CompletableFuture<String> relayLoop = new CompletableFuture<>();
        final CompletableFuture<Long> relayNanos = new CompletableFuture<>();
        final ByteService service = new ByteService((method, options, replies) -> {
            if (method == ByteMethod.serverStream) {
                // Direct mode: opened on connection B's event loop. Held open; written to only by the relay.
                slowLoop.complete(Thread.currentThread().getName());
                slowReplies.set(replies);
                return hold(replies);
            }
            final TestPipeline pipeline = new TestPipeline(
                    request -> {
                        // Direct mode: this runs on connection A's event loop.
                        relayLoop.complete(Thread.currentThread().getName());
                        final long start = System.nanoTime();
                        for (int i = 0; i < 100; i++) {
                            slowReplies.get().onNext(Bytes.wrap(new byte[64 * KIB]));
                        }
                        relayNanos.complete(System.nanoTime() - start);
                        replies.onNext(request);
                        replies.onComplete();
                    },
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            return pipeline;
        });
        // Two worker loops: the two connections are given to different loops in turn.
        final PbjNettyServer server = servers.start(
                listener -> listener.service(service)
                        .callbackMode(CallbackMode.DIRECT)
                        .connection(ConnectionSettings.builder()
                                .maxPendingOutboundBytesPerStream(256 * KIB)
                                .writeTimeout(Duration.ofSeconds(10))
                                .build()),
                builder -> builder.eventLoops(NettyEventLoops.owned(NettyTransport.NIO, 1, 2)));
        try (RawHttp2Client clientB = new RawHttp2Client(server.port(TestServers.LISTENER));
                RawHttp2Client clientA = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            clientB.autoWindowUpdate(false);
            final RawHttp2Client.StreamResult slow = clientB.headers(
                    1, RawHttp2Client.grpcHeaders(path(ByteMethod.serverStream), "application/grpc"), false);
            clientB.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            slowLoop.get(5, TimeUnit.SECONDS);

            final long start = System.nanoTime();
            final RawHttp2Client.StreamResult relay =
                    clientA.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.unary), "application/grpc"), false);
            clientA.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            clientA.ping(7).get(5, TimeUnit.SECONDS);
            final Duration pingTime = Duration.ofNanos(System.nanoTime() - start);

            assertThat(relayLoop.get(5, TimeUnit.SECONDS))
                    .startsWith("pbj-netty-worker")
                    .isNotEqualTo(slowLoop.get());
            // Parking would hold loop A for the 10 s write timeout.
            assertThat(Duration.ofNanos(relayNanos.get(5, TimeUnit.SECONDS))).isLessThan(Duration.ofSeconds(2));
            assertThat(pingTime).isLessThan(Duration.ofSeconds(2));
            assertThat(slow.rst.get(2, TimeUnit.SECONDS)).isEqualTo(Http2Error.CANCEL.code());
            assertThat(opened.getFirst().subscriptionCancelled.await(2, TimeUnit.SECONDS))
                    .isTrue();
            relay.done.get(5, TimeUnit.SECONDS);
            assertThat(relay.last().get("grpc-status").toString()).isEqualTo("0");
        }
    }

    /**
     * Two application threads writing to one stream under backpressure both wait and are both woken as the reader
     * catches up. The reader is slow for longer than the write timeout, but each wait is short, so the stream is never
     * reset.
     */
    @Test
    void concurrentWritersOnOneStreamBothProgress() throws Exception {
        final int writers = 2;
        final int perWriter = 200;
        final int messageSize = 16 * KIB;
        final ByteService service = new ByteService((method, options, replies) -> {
            final AtomicInteger finished = new AtomicInteger();
            final TestPipeline pipeline = new TestPipeline(
                    request -> {
                        for (int w = 0; w < writers; w++) {
                            final int writer = w;
                            Thread.ofPlatform().name("app-writer-" + w).start(() -> {
                                for (int i = 0; i < perWriter; i++) {
                                    final byte[] message = new byte[messageSize];
                                    ByteBuffer.wrap(message).putInt(writer).putInt(i);
                                    replies.onNext(Bytes.wrap(message));
                                }
                                if (finished.incrementAndGet() == writers) {
                                    replies.onComplete();
                                }
                            });
                        }
                    },
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service)
                .connection(ConnectionSettings.builder()
                        .maxPendingOutboundBytesPerStream(64 * KIB)
                        .writeTimeout(Duration.ofMillis(800))
                        .build()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            client.autoWindowUpdate(false);
            final int[] nextSeq = new int[writers];
            final AtomicInteger outOfOrder = new AtomicInteger();
            final AtomicInteger received = new AtomicInteger();
            final GrpcDeframer deframer = new GrpcDeframer(2 * messageSize, (flag, message) -> {
                final int writer = message.getInt(0);
                if (message.getInt(4) != nextSeq[writer]++) {
                    outOfOrder.incrementAndGet();
                }
                received.incrementAndGet();
            });
            final RawHttp2Client.StreamResult result = client.stream(1);
            result.dataConsumer = data -> {
                final byte[] bytes = new byte[data.readableBytes()];
                data.readBytes(bytes);
                deframer.add(bytes, 0, bytes.length);
            };
            client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.serverStream), "application/grpc"), false);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            // Slow for twice the write timeout, crediting a little every 25 ms.
            final long slowUntil = System.nanoTime() + Duration.ofMillis(1600).toNanos();
            while (System.nanoTime() < slowUntil) {
                client.windowUpdate(1, 8 * KIB);
                Thread.sleep(25);
            }
            assertThat(result.rst).isNotDone();
            client.autoWindowUpdate(true);
            client.windowUpdate(1, 16 * 1024 * KIB);
            result.done.get(30, TimeUnit.SECONDS);
            assertThat(result.rst).isNotDone();
            assertThat(result.last().get("grpc-status").toString()).isEqualTo("0");
            assertThat(received.get()).isEqualTo(writers * perWriter);
            assertThat(outOfOrder.get()).isZero();
        }
    }

    /**
     * In offload mode, cancelling a call runs the application's {@code Subscription.cancel()} on the callback
     * executor, so a slow cancel does not hold up the event loop and the other calls on the connection.
     */
    @Test
    void slowSubscriptionCancelDoesNotStallEventLoop() throws Exception {
        final CountDownLatch cancelStarted = new CountDownLatch(1);
        final AtomicReference<String> cancelThread = new AtomicReference<>();
        final ByteService service = new ByteService((method, options, replies) -> {
            if (method == ByteMethod.unary) {
                return echo(replies);
            }
            final TestPipeline pipeline = new TestPipeline(bytes -> {}, () -> {});
            replies.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                @Override
                public void request(final long n) {}

                @Override
                public void cancel() {
                    cancelThread.set(Thread.currentThread().getName());
                    cancelStarted.countDown();
                    try {
                        Thread.sleep(500);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server = servers.start(listener -> listener.service(service));
        final ManagedChannel channel = servers.channel(server);
        final Collector collector = new Collector();
        final StreamObserver<byte[]> requests = bidi(channel, collector);
        requests.onNext(HELLO);
        Await.until(Duration.ofSeconds(5), () -> !opened.isEmpty());
        requests.onError(new RuntimeException("cancel"));
        assertThat(cancelStarted.await(5, TimeUnit.SECONDS)).isTrue();
        final long start = System.nanoTime();
        final byte[] reply = ClientCalls.blockingUnaryCall(
                channel,
                ByteMethod.unary.descriptor(),
                CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS),
                HELLO);
        assertThat(reply).isEqualTo(HELLO);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(300));
        assertThat(cancelThread.get()).startsWith("pbj-grpc-");
    }

    /**
     * In offload mode, a reset while the application is inside {@code onNext} ends the call as cancelled at once, even
     * though the application is only told later: completing the call afterwards does not win.
     */
    @Test
    void offloadResetWhileAppInOnNextBeatsLaterCompletion() throws Exception {
        final RecordingMetrics metrics = new RecordingMetrics();
        final CountDownLatch inOnNext = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    bytes -> {
                        inOnNext.countDown();
                        try {
                            release.await();
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        replies.onComplete();
                    },
                    () -> {});
            replies.onSubscribe(pipeline.subscription());
            opened.add(pipeline);
            return pipeline;
        });
        final PbjNettyServer server =
                servers.start(listener -> listener.service(service), builder -> builder.metrics(metrics));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.bidi), "application/grpc"), false);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), false);
            assertThat(inOnNext.await(5, TimeUnit.SECONDS)).isTrue();
            client.rst(1, Http2Error.CANCEL.code());
            // Frames are handled in order: once the PING is acked, the server has handled the reset.
            client.ping(42).get(5, TimeUnit.SECONDS);
            release.countDown();

            final TestPipeline pipeline = opened.getFirst();
            assertThat(pipeline.error.get(5, TimeUnit.SECONDS))
                    .isInstanceOfSatisfying(
                            GrpcException.class, e -> assertThat(e.status()).isEqualTo(GrpcStatus.CANCELLED));
            assertThat(pipeline.subscriptionCancelled.await(2, TimeUnit.SECONDS))
                    .isTrue();
            assertThat(metrics.events.stream().filter(e -> e.startsWith("callCompleted:")))
                    .containsExactly("callCompleted:grpc:test.Bytes/bidi:" + GrpcStatus.CANCELLED);
        }
    }

    @Test
    void disconnectCancelsAllCalls() throws Exception {
        final ByteService service = new ByteService((method, options, replies) -> hold(replies));
        final PbjNettyServer server = servers.start(listener -> listener.service(service));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final String bidi = path(ByteMethod.bidi);
            final String serverStream = path(ByteMethod.serverStream);
            client.headers(1, RawHttp2Client.grpcHeaders(bidi, "application/grpc"), false);
            client.headers(3, RawHttp2Client.grpcHeaders(bidi, "application/grpc"), false);
            client.headers(5, RawHttp2Client.grpcHeaders(serverStream, "application/grpc"), false);
            client.data(5, RawHttp2Client.grpcFrame(HELLO), true);
            Await.until(Duration.ofSeconds(5), () -> opened.size() == 3);
        }
        for (final TestPipeline pipeline : opened) {
            assertThat(pipeline.subscriptionCancelled.await(2, TimeUnit.SECONDS))
                    .isTrue();
        }
        // Calls whose request side was still open are told with an error.
        final long cancelledRequests = opened.stream()
                .filter(pipeline -> !pipeline.endOfStream.isDone())
                .peek(pipeline -> assertThat(
                                pipeline.error.orTimeout(2, TimeUnit.SECONDS).join())
                        .isInstanceOfSatisfying(
                                GrpcException.class, e -> assertThat(e.status()).isEqualTo(GrpcStatus.CANCELLED)))
                .count();
        assertThat(cancelledRequests).isEqualTo(2);
    }

    @Test
    void inboundBackpressureFromParkingHandler() throws Exception {
        final int window = 256 * KIB;
        final int messageSize = 64 * KIB;
        final int messages = 800; // 50 MiB
        final RecordingMetrics metrics = new RecordingMetrics();
        final CountDownLatch parked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger delivered = new AtomicInteger();
        final ByteService service = new ByteService((method, options, replies) -> {
            final TestPipeline pipeline = new TestPipeline(
                    bytes -> {
                        if (delivered.incrementAndGet() == 1) {
                            parked.countDown();
                            try {
                                release.await();
                            } catch (final InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    },
                    () -> {
                        replies.onNext(Bytes.wrap(
                                ByteBuffer.allocate(4).putInt(delivered.get()).array()));
                        replies.onComplete();
                    });
            replies.onSubscribe(pipeline.subscription());
            return pipeline;
        });
        final PbjNettyServer server = servers.start(
                listener -> listener.service(service)
                        .maxMessageSizeBytes(2 * messageSize)
                        .http2(Http2Settings.builder().initialWindowSize(window).build()),
                builder -> builder.metrics(metrics));
        final ManagedChannel channel = servers.channel(server);
        final Collector replies = new Collector();
        final StreamObserver<byte[]> requests = bidi(channel, replies);
        final byte[] message = new byte[messageSize];
        for (int i = 0; i < messages; i++) {
            requests.onNext(message);
        }
        requests.onCompleted();
        assertThat(parked.await(5, TimeUnit.SECONDS)).isTrue();
        final long bound = window + messageSize + 5;
        try {
            for (int i = 0; i < 20; i++) {
                assertThat(metrics.receivedBytes.get()).isLessThanOrEqualTo(bound);
                Thread.sleep(50);
            }
        } finally {
            release.countDown();
        }
        replies.done.get(30, TimeUnit.SECONDS);
        assertThat(ByteBuffer.wrap(replies.messages.getFirst()).getInt()).isEqualTo(messages);
    }

    private static String path(final ByteMethod method) {
        return "/" + ByteService.FULL_NAME + "/" + method.name();
    }

    private static CompletableFuture<Status> start(final ClientCall<byte[], byte[]> call) {
        final CompletableFuture<Status> closed = new CompletableFuture<>();
        call.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onClose(final Status status, final Metadata trailers) {
                        closed.complete(status);
                    }
                },
                new Metadata());
        return closed;
    }

    private static StreamObserver<byte[]> bidi(final ManagedChannel channel, final Collector collector) {
        return ClientCalls.asyncBidiStreamingCall(
                channel.newCall(ByteMethod.bidi.descriptor(), CallOptions.DEFAULT), collector);
    }

    /** Collects response messages and the outcome of a call. */
    private static final class Collector implements StreamObserver<byte[]> {
        final List<byte[]> messages = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> done = new CompletableFuture<>();

        void awaitCount(final int count) {
            Await.until(Duration.ofSeconds(5), () -> messages.size() >= count);
        }

        @Override
        public void onNext(final byte[] value) {
            messages.add(value);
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
